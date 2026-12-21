#!/usr/bin/env snabb
;; Run Bombadil against headless segel + kaj + skal + varv inbox.
;; Args: [--time S] [--seed N] [--reproduce TRACE] [--shrink TRACE] [--keep]
;; Env:  KAJ_BIN, SEGEL_BIN override Guix-installed binaries.

(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def here (str (fs/parent (fs/absolutize *file*))))
(def repo (str (fs/parent (fs/parent (fs/parent (fs/parent here))))))

(defn opt [flag default]
  (or (second (drop-while #(not= flag %) *command-line-args*)) default))
(defn flag? [flag] (some #{flag} *command-line-args*))

(defn resolve-bin [env-k fallback-path guix-expr]
  (or (System/getenv env-k)
      (when (fs/executable? fallback-path) fallback-path)
      (let [r (p/sh {:dir repo :err :inherit} "guix" "build" "-L" "modules" "-e" guix-expr)]
        (when-not (zero? (:exit r)) (println env-k "did not build") (System/exit 1))
        (str (str/trim (last (str/split-lines (:out r)))) "/bin/" (fs/file-name fallback-path)))))

(defn tail-keys [root n]
  (let [f (some->> (fs/glob root "run-*/tty.log") (sort-by #(fs/last-modified-time %)) last str)]
    (when (and f (fs/exists? f))
      (->> (str/split-lines (slurp f))
           (keep #(second (re-find #" key (.*)" %)))
           (take-last n)))))

(defn kill-owned! [root]
  (doseq [pf (fs/glob root "**/pids")
          pid (str/split-lines (slurp (str pf)))
          :when (re-matches #"\d+" pid)]
    (p/sh "kill" "-9" pid)))

(defn -main []
  (let [time-s (parse-long (opt "--time" "180"))
        seed (opt "--seed" (str (rand-int 1000000)))
        reproduce (opt "--reproduce" nil)
        shrink (opt "--shrink" nil)
        root (str (fs/create-temp-dir {:prefix "kaj-bombadil-"}))
        trace (str root "/trace.bin")
        segel (resolve-bin "SEGEL_BIN" "/run/current-system/profile/bin/segel" "(@ (engstrand packages segel) segel)")
        kaj (resolve-bin "KAJ_BIN" (str (System/getProperty "user.home") "/.guix-home/profile/bin/kaj") "(@ (engstrand packages kaj) kaj)")
        tern (System/getenv "TERN_BIN")
        sut (cond-> ["snabb" (str here "/kaj-tty.bb") "--segel" segel "--kaj" kaj "--root" (str root "/tty") "--seed" seed]
              tern (conj "--tern" tern))
        common ["--specification" (str here "/kaj-tty.ts") "--columns" "140" "--rows" "40" "--quiescence-timeout-ms" "350"]
        cmd (if shrink
              (concat ["bombadil" "terminal" "shrink" "--trace" shrink "--output-path" trace
                       "--time-limit" (str time-s "s")]
                      (when-let [pr (opt "--property" nil)] ["--property" pr])
                      common ["--"] sut)
              (concat ["bombadil" "terminal" "test" "--time-limit" (str time-s "s") "--exit-on-violation"
                       "--output-path" trace "--output-path-overwrite"]
                      (when reproduce ["--reproduce" reproduce])
                      common ["--"] sut))
        _ (println "kaj bombadil: kaj=" kaj "segel=" segel "seed=" seed "root=" root)
        _ (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable #(kill-owned! root)))
        r (try @(p/process (vec cmd) {:out :string :err :string :in nil :dir root})
               (finally (kill-owned! root)))
        text (str (:out r) "\n" (:err r))
        report (->> (str/split-lines text)
                    (remove #(str/blank? (str/trim %)))
                    (drop-while #(not (re-find #"was violated|Exited|Shrink|shrunk|smallest" %))))
        crashed? (boolean (re-find #"Exited as process terminated" text))
        ok? (and (zero? (:exit r)) (not crashed?))]
    (spit (str root "/bombadil.log") text)
    (println (str/join "\n" (take-last 60 report)))
    (println "last keys:" (str/join " " (tail-keys (str root "/tty") 40)))
    (if ok?
      (do (when-not (flag? "--keep") (fs/delete-tree root))
          (println "kaj bombadil: no violation in" time-s "s"))
      (do (println "trace:" trace)
          (println "logs:" (str root "/tty") "(tty.log, segel.err, kaj.err)")
          (println "reproduce: snabb" (str here "/run.bb") "--reproduce" trace "--seed" seed)
          (println "shrink:    snabb" (str here "/run.bb") "--shrink" trace "--seed" seed)))
    (System/exit (if ok? 0 (if (zero? (:exit r)) 1 (:exit r))))))

(-main)
