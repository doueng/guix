#!/usr/bin/env snabb
;; Headless QEMU TCG -icount time-warping Guix System VM harness.
;; Runs without KVM (works on guix-builder and laptop alike) and warps virtual
;; guest time across idle waits so 4+ hours of Shepherd/mcron timers complete
;; in seconds of wall-clock time.
;;
;; Optional flags:
;;   --shift N        icount shift (default: 1 = 2ns/insn; avoids shift=auto fighting sleep=off)
;;   --record FILE    enable QEMU deterministic RR recording to FILE
;;   --replay FILE    replay an existing QEMU RR log from FILE
;;   --log FILE       console log destination
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def root (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) "../../.."))))

(defn parse-args [args]
  (loop [xs args opts {:shift "1"}]
    (if-let [a (first xs)]
      (case a
        "--shift"  (recur (nnext xs) (assoc opts :shift (second xs)))
        "--record" (recur (nnext xs) (assoc opts :record (second xs)))
        "--replay" (recur (nnext xs) (assoc opts :replay (second xs)))
        "--log"    (recur (nnext xs) (assoc opts :log (second xs)))
        (recur (next xs) (assoc opts :log a)))
      opts)))

(def opts (parse-args *command-line-args*))
(def log (or (:log opts) (str (fs/create-temp-dir {:prefix "system-vm-"}) "/console.log")))

(def guix
  (let [p (str (fs/home) "/.config/guix/current/bin/guix")]
    (if (fs/executable? p) p "guix")))

(def script
  (str/trim (:out (p/shell {:out :string}
                           guix "system" "vm" "--no-graphic"
                           "--no-offload" "--max-jobs=2"
                           "-L" (str root "/modules")
                           (str "--expose=" root "=/repo")
                           (str root "/desktop/build/system-vm/vm.scm")))))

(def icount-arg
  (str "shift=" (:shift opts) ",align=off,sleep=off"
       (when-let [r (:record opts)] (str ",rr=record,rrfile=" r))
       (when-let [r (:replay opts)] (str ",rr=replay,rrfile=" r))))

(def qemu-args
  ["timeout" "600" script
   "-M" "virt" "-cpu" "max" "-smp" "1" "-m" "2048" "-nic" "none"
   "-icount" icount-arg
   "-rtc" "base=2026-01-01T00:00:00,clock=vm"])

(println "console:" log)
(println "icount: " icount-arg)

(let [t0 (System/nanoTime)
      warp-start (atom nil)
      warp-guest (atom nil)
      vm (p/process qemu-args {:in "" :err :out})
      done (with-open [out (java.io.BufferedReader. (java.io.InputStreamReader. (:out vm)))
                       w (clojure.java.io/writer log)]
             (loop []
               (when-let [line (.readLine out)]
                 (.write w (str line "\n"))
                 (.flush w)
                 (if-let [[_ text] (re-find #"SYS-VM (.*)" line)]
                   (do
                     (println (str/trim text))
                     (when (str/starts-with? text "START")
                       (reset! warp-start (System/nanoTime)))
                     (when-let [[_ g] (re-find #"guest_sec=([0-9.]+)" text)]
                       (reset! warp-guest (parse-double g)))
                     (or (second (re-find #"^DONE (\d+)" text)) (recur)))
                   (recur)))))
      wall-sec (/ (- (System/nanoTime) t0) 1e9)
      test-sec (when @warp-start (/ (- (System/nanoTime) @warp-start) 1e9))
      speedup (when (and @warp-guest test-sec (pos? test-sec)) (/ @warp-guest test-sec))]
  (p/destroy-tree vm)
  (println (format "wall=%.1fs test=%.1fs guest=%.1fs speedup=%.0fx"
                   wall-sec (or test-sec 0.0) (or @warp-guest 0.0) (or speedup 0.0)))
  (let [ok? (and (= "0" done) (some? speedup) (>= speedup 20.0))]
    (when (and (= "0" done) (not (and (some? speedup) (>= speedup 20.0))))
      (binding [*out* *err*]
        (println (format "FAIL: expected >= 20x time-warp speedup, got %.1fx" (or speedup 0.0)))))
    (System/exit (if ok? 0 1))))
