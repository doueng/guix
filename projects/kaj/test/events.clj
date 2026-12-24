;; Event-driven waits for the e2e tests: each blocks on something the process under
;; test sends (a line it prints, a ctl reply it holds open, an event a socket streams)
;; with a deadline, never on a sleep between retries.
(require '[babashka.process :as p]
         '[babashka.fs :as fs])

;; Only a hang reaches this: it is far past what a loaded machine needs, and costs nothing
;; when the awaited thing comes.
(def hang-ms 120000)

(defn prompt-cmd
  "Shell input that runs CMD and then sets a prompt showing <TAG>. The echo of the typed
  line cannot show it (the quotes split it), so <TAG> on screen means CMD's output is
  complete and the shell has nothing more to print."
  [cmd tag]
  (str cmd "; PS1='<'" tag "'> '\r"))

(defn line-watch
  "Reads STREAM line by line on a background thread, echoing each line to stdout."
  [stream]
  (let [st (atom {:lines [] :waits []})
        rdr (java.io.BufferedReader. (java.io.InputStreamReader. stream))]
    (future
      (doseq [l (line-seq rdr)]
        (println "  |" l)
        (let [{:keys [lines waits]} (swap! st update :lines conj l)
              idx (dec (count lines))]
          (doseq [[re pr after] waits]
            (when (>= idx after)
              (when-let [m (re-find re l)] (deliver pr m)))))))
    st))

(defn mark
  "The index the next line will have: await-line :after it skips everything printed so far."
  [st]
  (count (:lines @st)))

(defn await-line
  "The first match of RE in a line at index AFTER or later, or nil after MS."
  [st re ms & {:keys [after] :or {after 0}}]
  (let [pr (promise)]
    (swap! st update :waits conj [re pr after])
    (when-let [m (some #(re-find re %) (drop after (:lines @st)))] (deliver pr m))
    (deref pr ms nil)))

(defn lines-text [st] (clojure.string/join "\n" (:lines @st)))

(defn await-check
  "The first truthy (F), checked now and again after each line ST receives, or nil after MS."
  [st f ms]
  (let [pr (promise)
        k (gensym "await-check")
        try-f #(when-let [v (try (f) (catch Exception _ nil))] (deliver pr v))]
    (add-watch st k (fn [_ _ old new] (when (not= (count (:lines old)) (count (:lines new))) (try-f))))
    (try-f)
    (try (deref pr ms nil) (finally (remove-watch st k)))))

(defn unix-lines
  "Connects to the Unix socket PATH, sends REQ, and returns [channel line-watch] over its replies."
  [path req]
  (let [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of ^String path))]
    (.write ch (java.nio.ByteBuffer/wrap (.getBytes (str req "\n") "UTF-8")))
    [ch (line-watch (java.nio.channels.Channels/newInputStream ch))]))
