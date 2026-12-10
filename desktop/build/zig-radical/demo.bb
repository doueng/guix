#!/usr/bin/env snabb
;; T289 demo: edit Tern's source and see the running editor change.
;;
;;   snabb desktop/build/zig-radical/demo.bb clj    record it headless: Tern in a pty, five edits
;;                                               to tern/default.clj, each timed from the save
;;                                               to the new code running, screens before/after
;;   snabb desktop/build/zig-radical/demo.bb live   Tern in this terminal with hot reload on: edit
;;                                               any file under ~/projects/tern/src/clj and
;;                                               the next key runs the new code
;;   snabb desktop/build/zig-radical/demo.bb zig    the Zig tier on guix-builder: edit-to-binary under
;;                                               zig build --watch -fincremental, x86_64
;;                                               self-hosted backend vs aarch64 LLVM (bench.bb)
;;
;; Options: --tern PATH (default: tern on PATH), --src DIR (default ~/projects/tern).
;; The clj tier needs no build: tern-hot.clj, beside this file, is loaded from
;; a throwaway init.clj and polls the sources every 10 ms. Nothing here
;; edits the checkout: clj copies src/clj to a temp dir and edits the copy.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str] '[snabb.pty :as pty])

(def here (str (fs/parent (fs/absolutize *file*))))
(def args (vec *command-line-args*))
(defn opt [k d] (if-let [i (some #(when (= k (args %)) %) (range (count args)))] (args (inc i)) d))
(def tern (str (fs/canonicalize (or (opt "--tern" nil) (str (fs/which "tern"))))))
(def src (str (fs/absolutize (opt "--src" (str (fs/home) "/projects/tern")))))
(def hot (str here "/tern-hot.clj"))

;; Tern's own test/screen.clj is the terminal: a pty and a small emulator.
(defn- now-ms [] (/ (System/nanoTime) 1e6))

(defn- hot-log-lines [log] (if (fs/exists? log) (str/split-lines (slurp log)) []))

(defn drive
  "Tern on a copy of SRC's src/clj with tern-hot.clj loaded, five edits to
  tern/default.clj, each timed from the save to the new code running: the
  record clj-demo prints."
  []
  (load-file (str src "/test/screen.clj"))
  (let [screen (fn [sym] @(resolve (symbol "screen" (name sym))))
        [mk pump send! text dump close! rows] (map screen '[screen pump send! text dump close! rows])
        d (str (fs/create-temp-dir {:prefix "tern-hot."}))
        editor (str d "/editor")
        cfg (str d "/cfg/tern")
        log (str d "/hot.log")
        _ (fs/create-dirs (str editor "/src"))
        _ (fs/copy-tree (str src "/src/clj") (str editor "/src/clj"))
        _ (fs/create-dirs cfg)
        _ (spit (str cfg "/init.clj") (format "(ns user.config (:require [tern.api :as t]))\n(load-file \"%s\")\n" hot))
        _ (spit (str d "/a.txt") "hello from the hot-reload demo\n")
        env {"HOME" d "TERN_LEADER" "/dev/null" "XDG_RUNTIME_DIR" d "XDG_CONFIG_HOME" (str d "/cfg")
             "XDG_STATE_HOME" (str d "/state") "TERN_SRC" editor "TERN_HOT_LOG" log}
        s (mk [tern "a.txt"] 100 8 env d)
        msg #(str/trimr (text s (dec (rows s))))
        default-clj (str editor "/src/clj/tern/default.clj")]
    (try
      (pump s 0.15 5)
      (send! s " w=")
      (let [before (dump s)
            runs (vec (for [i (range 1 6)]
                        (let [txt (str/replace (slurp default-clj) #"\(t/message \"windows [^\"]*\"\)"
                                               (str "(t/message \"windows balanced, hot edit " i "\")"))
                              t0 (now-ms)
                              wall0 (System/currentTimeMillis)]
                          (spit default-clj txt)
                          (loop [] (when (and (< (- (now-ms) t0) 5000) (< (count (hot-log-lines log)) i))
                                     (pump s 0.005 0.01) (recur)))
                          (let [rec (last (hot-log-lines log))]
                            (pump s 0.05 0.3)
                            (send! s " w=")
                            {:edit i
                             :save_to_running_ms (/ (Math/round (* 10.0 (- (parse-long (second (re-find #":at (\d+)" rec))) wall0))) 10.0)
                             :load_ms (/ (Math/round (* 10.0 (parse-double (second (re-find #":ms ([0-9.]+)" rec))))) 10.0)
                             :screen_says (msg)}))))
            after (dump s)
            _ (send! s ":q\r")
            quit? (let [t0 (now-ms)]
                    (loop [] (cond (pty/wait (:p @s) {:timeout-ms 0}) true
                                   (< (- (now-ms) t0) 3000) (do (pump s 0.05 0.1) (recur))
                                   :else false)))]
        {:tern tern :runs runs :before before :after after :quit_ok quit?})
      (finally
        (close! s)
        (fs/delete-tree d)))))

(defn clj-demo []
  (let [out (str (fs/create-temp-file {:prefix "tern-hot-" :suffix ".json"}))
        res (try (drive) (catch Exception e (binding [*out* *err*] (println (ex-message e))) nil))
        _ (when res (spit out (cheshire.core/generate-string res {:pretty true})))]
    (when-not res (println "the pty driver failed") (System/exit 1))
    (println "Tern:" (:tern res))
    (println "\nBefore (SPC w = in the running Tern):")
    (println (:before res))
    (println "\nEdit tern/default.clj (a copy), save, press SPC w = again:")
    (println (format "%-5s %-22s %-10s %s" "edit" "save -> running (ms)" "load (ms)" "the running Tern says"))
    (doseq [{:keys [edit save_to_running_ms load_ms screen_says]} (:runs res)]
      (println (format "%-5d %-22s %-10s %s" edit save_to_running_ms load_ms screen_says)))
    (println "\nAfter:")
    (println (:after res))
    (println (if (:quit_ok res) "\n:q quit cleanly with the reloader running." "\n:q did not quit within 3 s."))
    (println "Record:" out)))

(defn live []
  (let [d (str (fs/create-temp-dir {:prefix "tern-live-"}))
        user-init (str (or (System/getenv "XDG_CONFIG_HOME") (str (fs/home) "/.config")) "/tern/init.clj")]
    (fs/create-dirs (str d "/tern"))
    (spit (str d "/tern/init.clj")
          (str "(ns user.config (:require [tern.api :as t]))\n"
               (when (fs/exists? user-init) (format "(load-file %s)\n" (pr-str user-init)))
               (format "(load-file %s)\n" (pr-str hot))))
    (println "Tern with hot reload of" (str src "/src/clj") "- edit a file there, then press a key here.")
    (Thread/sleep 1200)
    (p/exec {:extra-env {"XDG_CONFIG_HOME" d "TERN_SRC" src}} tern (str src "/src/clj/tern/default.clj"))))

(case (first args)
  "clj" (clj-demo)
  "live" (live)
  "zig" (p/exec "snabb" (str here "/bench.bb"))
  (do (println "usage: snabb desktop/build/zig-radical/demo.bb clj|live|zig [--tern PATH] [--src DIR]") (System/exit 2)))
