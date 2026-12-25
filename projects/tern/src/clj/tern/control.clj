(ns tern.control
  (:require [clojure.edn :as edn]
            [tern.api :as t]
            [tern.reload :as reload]))

(defonce sources
  (atom {}))

(defn view-source!
  [key list-fn open-fn]
  (swap! sources assoc key {:list list-fn :open open-fn}))

(def wait-ms 3000)

(defn on-loop
  [f]
  (let [p (promise)]
    (t/post! #(deliver p (try {:ok (f)} (catch Throwable e {:error (or (ex-message e) (str e))}))))
    (let [{:keys [ok error] :as r} (deref p wait-ms ::late)]
      (cond (= ::late r) (throw (ex-info "Tern is busy" {}))
            error (throw (ex-info error {}))
            :else ok))))

(defn snapshot
  []
  (let [bufs (tern.core/buffers)
        name-of (into {} (map (juxt :handle :name)) bufs)
        wins (tern.core/windows)
        cur (tern.core/window)
        shown (set (map :buffer wins))]
    {:windows (mapv (fn [{:keys [index buffer]}]
                      {:index index :buffer buffer :name (name-of buffer) :current (= index cur)})
                    wins)
     :buffers (mapv (fn [b] (-> (select-keys b [:handle :name :path :dirty])
                                (assoc :shown (contains? shown (:handle b)))))
                    bufs)}))

(defn views
  []
  (vec (for [[k {:keys [list]}] (sort-by key @sources)
             v (try (list) (catch Throwable _ nil))]
         (assoc (select-keys v [:id :title]) :module k))))

(defn show-buffer!
  [h]
  (when-not (some #(= h (:handle %)) (tern.core/buffers))
    (throw (ex-info (str "no buffer " h) {})))
  (if-let [w (some #(when (= h (:buffer %)) %) (tern.core/windows))]
    (tern.core/select-window! (:index w))
    (tern.core/show-buffer! h)))

(defn answer
  [{:keys [op index handle module id]}]
  (try
    (case op
      :list (assoc (on-loop snapshot) :views (on-loop views) :pid (:pid @reload/me))
      :window (do (on-loop #(tern.core/select-window! index)) {:ok true})
      :buffer (do (on-loop #(show-buffer! handle)) {:ok true})
      :view (let [{:keys [open]} (get @sources module)]
              (when-not open (throw (ex-info (str "no views from " module) {})))
              (on-loop #(open id))
              {:ok true})
      {:error (str "no op " (pr-str op))})
    (catch Throwable e {:error (or (ex-message e) (str e))})))

(defonce server (atom nil))

(defn- serve! [c]
  (try (let [in (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream c) "UTF-8"))
             out (java.io.OutputStreamWriter. (.getOutputStream c) "UTF-8")
             req (try (edn/read-string (.readLine in)) (catch Throwable _ nil))
             reply (if (map? req) (answer req) {:error "send one EDN map on a line"})]
         (.write out (str (pr-str reply) "\n"))
         (.flush out))
       (catch Throwable _ nil)
       (finally (try (.close c) (catch Throwable _ nil)))))

(defn stop! []
  (when-let [s @server]
    (reset! server nil)
    (try (.close s) (catch Throwable _ nil))))

(defn start!
  []
  (when-not @server
    (let [s (java.net.ServerSocket. 0 50 (java.net.InetAddress/getByName "127.0.0.1"))]
      (reset! server s)
      (swap! reload/me assoc :control (.getLocalPort s)
             :rex-block (System/getenv "REX_BLOCK") :rex-session (System/getenv "REX_SESSION"))
      (reload/register!)
      (t/add-hook! :quit ::control stop!)
      (future
        (loop []
          (when-let [c (try (.accept s) (catch Throwable _ nil))]
            (future (serve! c))
            (recur)))))))
