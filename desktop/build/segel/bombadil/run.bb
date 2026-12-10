#!/usr/bin/env snabb
;; Bombadil against a headless segel (T317): random windows, clients, keys,
;; clicks, workspaces and layouts, judged by segel-tty.ts. See README.md.
;;
;;   bb desktop/build/segel/bombadil/run.bb [--time S] [--seed N] [--real ghostty,chrome] [--strict] [--keep]
;;   bb desktop/build/segel/bombadil/run.bb --reproduce TRACE [--seed N]
;;   bb desktop/build/segel/bombadil/run.bb --shrink TRACE [--property NAME] [--time S]
;;
;; segel is SEGEL_BIN, else the guix build of (engstrand packages segel). It runs
;; headless in a scratch directory, never on the person's session.

(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def here (str (fs/parent (fs/absolutize *file*))))
(def repo (str (fs/parent (fs/parent (fs/parent (fs/parent here))))))

(defn opt [flag default]
  (or (second (drop-while #(not= flag %) *command-line-args*)) default))
(defn flag? [flag] (some #{flag} *command-line-args*))

(defn mem-available-mb []
  (some->> (slurp "/proc/meminfo") (re-find #"MemAvailable:\s+(\d+)") second parse-long (* 1/1024) long))

(defn segel-bin []
  (or (System/getenv "SEGEL_BIN")
      (let [r (p/sh {:dir repo :err :inherit} "guix" "build" "-L" "modules" "-e" "(@ (engstrand packages segel) segel)")]
        (when-not (zero? (:exit r)) (println "segel did not build") (System/exit 1))
        (str (str/trim (last (str/split-lines (:out r)))) "/bin/segel"))))

(defn bin-dir []
  (let [r (p/sh {:err :inherit} "snabb" (str here "/build.bb"))]
    (when-not (zero? (:exit r)) (println "probe and vkbd did not build") (System/exit 1))
    (str/trim (:out r))))

(defn tail-keys [root n]
  (let [f (some->> (fs/glob root "run-*/tty.log") (sort-by #(fs/last-modified-time %)) last str)]
    (when (and f (fs/exists? f))
      (->> (str/split-lines (slurp f))
           (keep #(second (re-find #" key (.*)" %)))
           (take-last n)))))

(defn kill-leftovers!
  "Kill what the harness started under ROOT: the pids it listed, then anything
  whose command line names ROOT (Chrome's profile, the private buses)."
  [root]
  (doseq [pf (fs/glob root "**/pids")
          pid (str/split-lines (slurp (str pf)))
          :when (re-matches #"\d+" pid)]
    (p/sh "kill" "-9" pid))
  (doseq [pid (str/split-lines (:out (p/sh "pgrep" "-f" root)))
          :when (re-matches #"\d+" pid)]
    (p/sh "kill" "-9" pid)))

(defn -main []
  (let [need 1200
        avail (mem-available-mb)]
    (when (and avail (< avail need))
      (println "segel bombadil: only" avail "MB available of" need "needed; try later")
      (System/exit 75)))
  (let [time-s (parse-long (opt "--time" "120"))
        seed (opt "--seed" (str (rand-int 1000000)))
        reproduce (opt "--reproduce" nil)
        shrink (opt "--shrink" nil)
        root (str (fs/create-temp-dir {:prefix "segel-bombadil-"}))
        trace (str root "/trace.bin")
        segel (segel-bin)
        bins (bin-dir)
        sut (concat ["snabb" (str here "/segel-tty.bb") "--segel" segel "--bin" bins "--root" (str root "/tty") "--seed" seed
                     "--real" (opt "--real" "")]
             (when (flag? "--strict") ["--strict"]))
        common ["--specification" (str here "/segel-tty.ts") "--columns" "140" "--rows" "40" "--quiescence-timeout-ms" "250"]
        cmd (if shrink
              (concat ["bombadil" "terminal" "shrink" "--trace" shrink "--output-path" trace
                       "--time-limit" (str time-s "s")]
                      (when-let [pr (opt "--property" nil)] ["--property" pr])
                      common ["--"] sut)
              (concat ["bombadil" "terminal" "test" "--time-limit" (str time-s "s") "--exit-on-violation"
                       "--output-path" trace "--output-path-overwrite"]
                      (when reproduce ["--reproduce" reproduce])
                      common ["--"] sut))
        _ (println "segel bombadil:" segel "seed" seed "root" root)
        _ (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable #(kill-leftovers! root)))
        r (try @(p/process (vec cmd) {:out :string :err :string :in nil :dir root})
               (finally (kill-leftovers! root)))
        text (str (:out r) "\n" (:err r))
        report (->> (str/split-lines text)
                    (remove #(str/blank? (str/trim %)))
                    (drop-while #(not (re-find #"was violated|Exited|Shrink|shrunk|smallest" %))))]
    (spit (str root "/bombadil.log") text)
    (println (str/join "\n" (take-last 60 report)))
    (println "last keys:" (str/join " " (tail-keys (str root "/tty") 40)))
    (if (zero? (:exit r))
      (do (when-not (flag? "--keep") (fs/delete-tree root))
          (println "segel bombadil: no violation in" time-s "s"))
      (do (println "trace:" trace)
          (println "logs:" (str root "/tty") "(tty.log, segel.err)")
          (println "reproduce: bb" (str here "/run.bb") "--reproduce" trace "--seed" seed)
          (println "shrink:    bb" (str here "/run.bb") "--shrink" trace "--seed" seed)))
    (System/exit (:exit r))))

(-main)
