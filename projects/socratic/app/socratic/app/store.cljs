(ns socratic.app.store
  (:require [cljs.reader :as reader]))

(def ^:private db-name "socratic")
(defonce ^:private conn (atom nil))

(defn- open []
  (or @conn
      (reset! conn
              (js/Promise.
               (fn [ok fail]
                 (let [req (.open js/indexedDB db-name 1)]
                   (set! (.-onupgradeneeded req) (fn [_] (.createObjectStore (.-result req) "kv")))
                   (set! (.-onsuccess req) (fn [_] (ok (.-result req))))
                   (set! (.-onerror req) (fn [_] (fail (.-error req))))))))))

(defn- req->promise [req]
  (js/Promise. (fn [ok fail]
                 (set! (.-onsuccess req) (fn [_] (ok (.-result req))))
                 (set! (.-onerror req) (fn [_] (fail (.-error req)))))))

(defn get-key
  [k]
  (-> (open)
      (.then (fn [db] (req->promise (.get (.objectStore (.transaction db "kv" "readonly") "kv") (str k)))))
      (.then (fn [s] (when s (reader/read-string s))))
      (.catch (fn [_] nil))))

(defn put-key!
  [k v]
  (-> (open)
      (.then (fn [db] (req->promise (.put (.objectStore (.transaction db "kv" "readwrite") "kv") (pr-str v) (str k)))))
      (.catch (fn [e] (js/console.warn "store" e)))))
