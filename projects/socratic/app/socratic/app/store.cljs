(ns socratic.app.store
  "A key-value store in IndexedDB, so cards, logs and the outbox survive
  offline and reloads. Values are EDN strings."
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
  "A promise of the value at K, or nil."
  [k]
  (-> (open)
      (.then (fn [db] (req->promise (.get (.objectStore (.transaction db "kv" "readonly") "kv") (str k)))))
      (.then (fn [s] (when s (reader/read-string s))))
      (.catch (fn [_] nil))))

(defn put-key!
  "Store V at K; a promise."
  [k v]
  (-> (open)
      (.then (fn [db] (req->promise (.put (.objectStore (.transaction db "kv" "readwrite") "kv") (pr-str v) (str k)))))
      (.catch (fn [e] (js/console.warn "store" e)))))
