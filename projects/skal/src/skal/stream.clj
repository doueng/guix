(ns skal.stream
  (:require [skal.table :as table])
  (:import [java.util.concurrent LinkedBlockingQueue TimeUnit]))

(def ^:dynamic *wait-ms* 150)

(defn- producer
  [v ^LinkedBlockingQueue q]
  (future (try (doseq [x v] (.put q [:item x]))
               (.put q [:end])
               (catch InterruptedException _ nil)
               (catch Throwable e (.put q [:error e])))))

(defn- next! [^LinkedBlockingQueue q ms]
  (let [[k x :as m] (if ms (.poll q (long (max 0 ms)) TimeUnit/MILLISECONDS) (.take q))]
    (if (= k :error) (throw x) m)))

(defn print-seq!
  "Prints seq v with print-text (a fn of a string of lines). Returns
  :screen when v filled a screen or ended quickly, :streamed otherwise."
  [v {:keys [max-rows color] :as opts} print-text]
  (let [q (LinkedBlockingQueue. 1)
        f (producer v q)
        deadline (+ (System/currentTimeMillis) *wait-ms*)]
    (try
      (loop [items []]
        (let [m (when (<= (count items) max-rows) (next! q (- deadline (System/currentTimeMillis))))]
          (cond
            (or (= :end (first m)) (> (count items) max-rows))
            (do (some-> (table/render items opts) print-text) :screen)
            (= :item (first m)) (recur (conj items (second m)))
            :else
            (let [maps? (and (seq items) (every? map? items))
                  fmt (atom (when maps? (table/row-format items (assoc opts :index true))))
                  line (fn [i x]
                         (if (and (map? x) (or @fmt (reset! fmt (table/row-format [x] (assoc opts :index true)))))
                           (let [h (when (zero? i) (:header @fmt))]
                             (clojure.string/join "\n" (concat h [((:row @fmt) i x)])))
                           (table/item-line i x color)))]
              (when (seq items)
                (print-text (clojure.string/join "\n" (map-indexed line items))))
              (loop [i (count items)]
                (let [[k x] (next! q nil)]
                  (when (= k :item)
                    (print-text (line i x))
                    (recur (inc i)))))
              :streamed))))
      (finally (future-cancel f)))))
