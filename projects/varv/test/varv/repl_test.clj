(ns varv.repl-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.conversation :as conversation]
            [varv.hermetic :as hermetic]
            [varv.repl :as repl]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]))

(use-fixtures :once hermetic/fixture)

(def ^:private http-report
  "What babashka's nREPL server printed for each GET to its port (T163)."
  ["ERROR: nil"
   "clojure.lang.ExceptionInfo: nREPL message must be a map."
   "Wrong first byte: 71 (must be 100). {}"
   "\tat sci.lang.Var.invoke(lang.cljc:219)"
   "\tat sci.impl.analyzer$return_call$reify__5364.eval(analyzer.cljc:1773)"])

(deftest a-connection-that-does-not-speak-nrepl-is-one-log-line
  (is (= ["before" "nREPL: closed a connection that did not speak nREPL, such as an HTTP request" "after"]
         (repl/quiet-log (concat ["before"] http-report ["after"]))))
  (is (= ["before" "nREPL: closed a connection that did not speak nREPL, such as an HTTP request"
          "nREPL: closed a connection that did not speak nREPL, such as an HTTP request" "after"]
         (repl/quiet-log (concat ["before"] (butlast http-report)
                                 [(str (last http-report) "Exception in thread \"nREPL-session-1\" ERROR: nil")]
                                 (rest http-report) ["after"])))
      "two reports interleaved")
  (is (= ["ERROR: a real one" "java.lang.Exception: kept" "\tat x"]
         (repl/quiet-log ["ERROR: a real one" "java.lang.Exception: kept" "\tat x"]))
      "other errors keep their stack"))

(deftest an-http-request-to-the-repl-port-leaves-it-answering
  (let [dir (str (fs/create-temp-dir {:prefix "varv-repl"}))
        conn (repl/start! {:dir dir :cwd dir})]
    (try
      (dotimes [_ 2]
        (with-open [s (java.net.Socket. "127.0.0.1" (int (:port conn)))]
          (doto (.getOutputStream s) (.write (.getBytes "GET / HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")) (.flush))
          (.read (.getInputStream s))))
      (is (= "42" (:value (repl/eval! conn "(+ 40 2)" 10000))) "the server goes on")
      (let [log (fn [] (slurp (str (conversation/file dir :repl-log))))
            deadline (+ (System/currentTimeMillis) 5000)]
        (while (and (< (count (re-seq #"did not speak nREPL" (log))) 2) (< (System/currentTimeMillis) deadline))
          (Thread/sleep 50))
        (is (= 2 (count (re-seq #"did not speak nREPL" (log)))))
        (is (not (str/includes? (log) "Wrong first byte")) "no stack trace"))
      (finally (repl/kill! conn) (fs/delete-tree dir)))))

(defn- alive? [pid] (fs/exists? (str "/proc/" pid)))

(defn- gone-within? [ms pids]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop []
      (cond (not-any? alive? pids) true
            (> (System/currentTimeMillis) end) false
            :else (do (Thread/sleep 100) (recur))))))

(deftest a-repl-exits-when-the-process-that-started-it-dies
  (let [dir (str (fs/create-temp-dir {:prefix "varv-orphan"}))
        code (str "(require 'varv.repl) (let [c (varv.repl/start! {:dir " (pr-str dir) " :cwd " (pr-str dir) "})]"
                  " (println (.pid (:proc (:proc c)))) (flush) (System/exit 0))")
        {:keys [out err]} (p/shell {:out :string :err :string :continue true}
                                   "snabb" "--config" (System/getProperty "babashka.config") "-e" code)
        pid (some-> out str/trim parse-long)]
    (try
      (is pid err)
      ;; T467: its lifeline closes with the parent, so it goes at once, not on a poll.
      (is (gone-within? 2000 [pid]) "the orphaned REPL went on running")
      (finally (when (and pid (alive? pid)) (p/shell {:continue true} "kill" "-9" (str pid)))
               (fs/delete-tree dir)))))

(deftest kill-tree-takes-down-children-that-ignore-sigterm
  ;; flatpak's bwrap outlives SIGTERM with Chrome inside it (T167).
  (let [proc (p/process "bash" "-c" "trap '' TERM; sleep 600 & sleep 600 & echo $!; wait")
        child (parse-long (str/trim (.readLine (java.io.BufferedReader. (java.io.InputStreamReader. (:out proc))))))
        pids (cons (.pid (:proc proc)) (map #(.pid %) (iterator-seq (.iterator (.descendants (.toHandle (:proc proc)))))))]
    (try
      (is (= 3 (count pids)))
      (is (some #{child} pids))
      (repl/kill-tree! proc)
      (is (gone-within? 3000 pids))
      (finally (run! #(p/shell {:continue true :err :discard} "kill" "-9" (str %)) (filter alive? pids))))))

(deftest the-test-runner-finds-a-repl-a-test-left-running
  (let [marker (str (random-uuid))
        proc (p/process {:extra-env {"BB_TEST_RUN" marker}} "bash" "-c" "exec -a 'snabb -e (require (quote [babashka.nrepl.server]))' sleep 30")
        cmdline (str "/proc/" (.pid (:proc proc)) "/cmdline")]
    ;; leaked-controllers returns at once when it finds nothing, so wait until bash has exec'd under load.
    (loop [n 50]
      (when (and (pos? n) (not (str/includes? (str (try (slurp cmdline) (catch Exception _ ""))) "snabb")))
        (Thread/sleep 100)
        (recur (dec n))))
    (try
      (is (= [(.pid (:proc proc))] (map :pid ((requiring-resolve 'varv.test-runner/leaked-controllers) marker))))
      (finally (repl/kill-tree! proc)))))
