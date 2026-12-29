(require '[babashka.process :as p]
         '[clojure.edn :as edn])

(defn socket-read [n]
  (with-open [server (java.net.ServerSocket. 0 1 (java.net.InetAddress/getByName "127.0.0.1"))
              client (java.net.Socket. "127.0.0.1" (.getLocalPort server))]
    (let [peer (.accept server)
          ;; A writer that fails has to close its end, or the read never returns.
          writer (future (with-open [peer peer]
                           (deref (promise) n nil)
                           (doto (.getOutputStream peer) (.write (.getBytes "x")) (.flush))))]
      ;; Lets the writer park first, so that the reader is the one waiting.
      (deref (promise) 1 nil)
      (.read (.getInputStream client))
      @writer
      n)))

(defn step [[op n]]
  (case op
    :timer (do (deref (promise) n nil) n)
    :sh (:out (p/sh "echo" (str n)))
    :child (do (p/sh "sleep" (str (/ n 1000.0))) n)
    :pipe (count (:out (p/sh {:in (apply str (repeat n "x"))} "cat")))
    :spawn @(future (deref (promise) n nil) n)
    :socket (socket-read n)
    :none n))

(let [threads (edn/read-string (first *command-line-args*))
      running (mapv (fn [steps] (future (mapv step steps))) threads)]
  (prn (mapv deref running)))
