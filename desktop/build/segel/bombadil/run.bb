#!/usr/bin/env snabb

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

(defn corpus!
  "Build segel's touchpad replay corpus into ROOT/corpus (key i replays a
  trace); SEGEL_SRC is the segel checkout, else this monorepo's projects/segel. nil without one."
  [root]
  (let [src (or (System/getenv "SEGEL_SRC")
                (let [mono (str repo "/projects/segel")]
                  (if (fs/directory? mono) mono (str (fs/home) "/projects/segel"))))
        out (str root "/corpus")]
    (when (fs/exists? (str src "/test/touch_corpus.bb"))
      (let [r (p/sh {:dir src :err :inherit} "snabb" "test/touch_corpus.bb" "build" out)]
        (when (zero? (:exit r)) out)))))

(defn tail-keys [root n]
  (let [f (some->> (fs/glob root "run-*/tty.log") (sort-by #(fs/last-modified-time %)) last str)]
    (when (and f (fs/exists? f))
      (->> (str/split-lines (slurp f))
           (keep #(second (re-find #" key (.*)" %)))
           (take-last n)))))

(defn kill-leftovers!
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
        pointer? (= "pointer" (opt "--suite" "wm"))
        corpus (when-not pointer? (corpus! root))
        sut (if pointer?
              ["snabb" (str here "/pointer-tty.bb") "--segel" segel "--root" (str root "/tty") "--seed" seed]
              (concat ["snabb" (str here "/segel-tty.bb") "--segel" segel "--bin" (bin-dir) "--root" (str root "/tty") "--seed" seed
                       "--real" (opt "--real" "")]
                      (when corpus ["--corpus" corpus])
                      (when (flag? "--strict") ["--strict"])))
        common ["--specification" (str here (if pointer? "/pointer-tty.ts" "/segel-tty.ts")) "--columns" "140" "--rows" "40"
                "--quiescence-timeout-ms" (if pointer? "1500" "250")]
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
          (println "reproduce: snabb" (str here "/run.bb") "--reproduce" trace "--seed" seed)
          (println "shrink:    snabb" (str here "/run.bb") "--shrink" trace "--seed" seed)))
    (System/exit (:exit r))))

(-main)
