(require '[babashka.process :as p]
         '[babashka.fs :as fs])

(def hang-ms 120000)

(defn prompt-cmd [cmd tag]
  (str cmd "; PS1='<'" tag "'> '\r"))

(defn line-watch [stream]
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

(defn mark [st]
  (count (:lines @st)))

(defn await-line [st re ms & {:keys [after] :or {after 0}}]
  (let [pr (promise)]
    (swap! st update :waits conj [re pr after])
    (when-let [m (some #(re-find re %) (drop after (:lines @st)))] (deliver pr m))
    (deref pr ms nil)))

(defn lines-text [st] (clojure.string/join "\n" (:lines @st)))

(defn await-check [st f ms]
  (let [pr (promise)
        k (gensym "await-check")
        try-f #(when-let [v (try (f) (catch Exception _ nil))] (deliver pr v))]
    (add-watch st k (fn [_ _ old new] (when (not= (count (:lines old)) (count (:lines new))) (try-f))))
    (try-f)
    (try (deref pr ms nil) (finally (remove-watch st k)))))

(defn unix-lines [path req]
  (let [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of ^String path))]
    (.write ch (java.nio.ByteBuffer/wrap (.getBytes (str req "\n") "UTF-8")))
    [ch (line-watch (java.nio.channels.Channels/newInputStream ch))]))
