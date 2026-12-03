(ns user.tern-hot
  "Dev-only hot reload of Tern's own Clojure: a daemon fiber polls
  $TERN_SRC/src/clj every 10 ms and loads a changed .clj into the running
  editor, so an edit to tern.default, tern.main or a module runs on the
  next key, with no Zig build. Load it from init.clj: (load-file \".../tern-hot.clj\").
  Each reload appends {:file :ms :at} to $TERN_HOT_LOG when set."
  (:require [tern.api :as t]))

(def root (str (or (System/getenv "TERN_SRC") (str (System/getenv "HOME") "/projects/editor")) "/src/clj"))

(defn- sources []
  (filter #(.endsWith (str %) ".clj") (file-seq (java.io.File. root))))

(defonce stamps (atom nil))

(defn- stamp-all [] (into {} (map (juxt str #(.lastModified %))) (sources)))

(defn check! []
  (let [now (stamp-all)
        old (or @stamps now)]
    (reset! stamps now)
    (doseq [[p m] now :when (not= m (get old p))]
      (let [t0 (System/nanoTime)
            r (try (load-file p) nil (catch Throwable e (or (ex-message e) (str e))))
            ms (/ (- (System/nanoTime) t0) 1e6)
            short (subs p (inc (count root)))]
        (when-let [log (System/getenv "TERN_HOT_LOG")]
          (spit log (str (pr-str {:file short :ms ms :at (System/currentTimeMillis) :error r}) "\n") :append true))
        (if r
          (t/error-message "hot reload" short "failed:" r)
          (t/message (format "hot reloaded %s in %.1f ms" short ms)))))))

(defn- changed? []
  (let [old @stamps] (and old (some (fn [[p m]] (not= m (get old p))) (stamp-all)))))

;; A fiber polls every 10 ms and posts the reload to the main loop, which
;; wakes for it, so a save runs within about 10 ms, not at the next tick of
;; the loop's 100 ms timer wait.
(defonce poller
  (doto (Thread. (fn [] (loop [] (Thread/sleep 10)
                             (when (changed?) (t/post! check!))
                             (recur))))
    (.setDaemon true)
    (.start)))
(t/every! ::hot 1000 check!)
