#!/usr/bin/env snabb
(ns exec-session
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [snabb.pty :as spty]))

(load-file "bench/pty.clj")

(def mark (String. (.getBytes "\u00a0  " "UTF-8") "ISO-8859-1"))
(defn- fail! [msg] (binding [*out* *err*] (println msg)) (System/exit 1))

(let [home (str (fs/create-temp-dir {:prefix "skal-exec-session-"}))
      s (pty/session ["snabb" "-cp" "src" "-m" "skal.main"]
                     {:extra-env {"XDG_CONFIG_HOME" home "XDG_DATA_HOME" home "XDG_CACHE_HOME" home
                                  "XDG_STATE_HOME" home "ENV" ""}})
      line! (fn [text wanted]
              (let [from (.length ^StringBuilder (:buf s))]
                (pty/send! s (str text "\r"))
                (pty/wait-for s wanted 10 from)
                (subs (str (:buf s)) from)))]
  (try
    (pty/wait-for s mark)
    (line! "exec skal-no-such-program" "command not found")
    (line! "exec sh < /no/such/file" "cannot open")
    (let [job (parse-long (second (re-find #"\[1\] (\d+)" (line! "sleep 314 &" "[1] "))))]
      (line! "exec sh" "repeat to end them")
      (when-not (fs/exists? (str "/proc/" job)) (fail! "the first exec ended the job"))
      (let [seen (do (line! "exec sh -c 'ls -l /proc/$$/fd; grep SigIgn /proc/self/status; exec sh'" "SigIgn:")
                     (line! "echo swit''ched" "switched")
                     (str (:buf s)))]
        (when-not (re-find #"SigIgn:\s+0+\s" seen) (fail! (str "signals left ignored: " seen)))
        (when-let [fds (seq (remove #{"0" "1" "2"} (map second (re-seq #"(\d+) -> " seen))))]
          (fail! (str "descriptors left open: " (vec fds) seen))))
      (let [seen (line! (str "echo pid=$$ job=$(ps -o stat= -p " job "); stty -a; echo do''ne") "done")]
        (when-not (str/includes? seen (str "pid=" (:pid (:p s)) " ")) (fail! (str "sh is not the shell's process: " seen)))
        (when-not (re-find #"job=(Z\S*)?\s" seen) (fail! (str "the job outlived the shell: " seen)))
        (doseq [mode ["icanon" "echo" "isig"]]
          (when-not (re-find (re-pattern (str "(?<![-\\w])" mode "\\b")) seen) (fail! (str "terminal left without " mode))))))
    (when-not (str/includes? (slurp (str home "/skal/history")) "exec sh -c") (fail! "exec is not in the history"))
    (println "exec ok")
    (finally
      (spty/kill (:p s) :kill)
      (spty/wait (:p s) {:timeout-ms 5000})
      (fs/delete-tree home))))
