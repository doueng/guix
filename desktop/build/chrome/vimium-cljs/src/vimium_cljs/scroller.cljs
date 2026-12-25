;; Ported from Vimium's scroller.js (MIT). Test-scrolls elements because scrollHeight/overflow lie.
(ns vimium-cljs.scroller)

(defn sign [x] (cond (or (nil? x) (js/isNaN x) (zero? x)) 0 (neg? x) -1 :else 1))

(defn delta [amount factor]
  (let [s (sign (* factor amount))] (if (zero? s) -1 s)))

(defn scrollable? [{:keys [does-scroll should]} el axis d]
  (boolean (and (does-scroll el axis d) (should el axis))))

(defn find-scrollable [{:keys [root containing] :as env} el axis d]
  (loop [el el]
    (cond (or (nil? el) (identical? el root)) root
          (scrollable? env el axis d) el
          :else (recur (or (containing el) root)))))

(defn first-scrollable
  ([{:keys [root does-scroll] :as env} body]
   (if (or (does-scroll root :y 1) (does-scroll root :y -1))
     root
     (first-scrollable env body ::descend)))
  ([{:keys [does-scroll should children area] :as env} el _]
   (if (and (or (does-scroll el :y 1) (does-scroll el :y -1)) (should el :y))
     el
     (some #(first-scrollable env % ::descend)
           (->> (children el)
                (keep (fn [c] (when-let [a (area c)] [c a])))
                (sort-by (fn [[_ a]] (- a)))
                (map first))))))
