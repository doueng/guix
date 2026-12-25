(ns tern.core)

(defonce left-in-insert (atom {}))

(defn- prune-left-in-insert!
  []
  (let [live (into #{} (map :handle) (buffers))]
    (swap! left-in-insert (fn [m] (into {} (filter (fn [[h _]] (live h))) m)))))

(defn- resume-insert!
  []
  (let [h (:handle (current-buffer))]
    (when-let [{:keys [cursor mode]} (get @left-in-insert h)]
      (swap! left-in-insert dissoc h)
      (when-not (= mode (tern.core/mode))
        (feed-keys (if (= mode :replace) "R" "i"))
        (set-cursor! (min cursor (buf-len)))))))

(defn switch-window!
  ([go] (switch-window! go {:save? true :restore? true}))
  ([go {:keys [save? restore?] :or {save? true restore? true}}]
   (let [m (mode)
         h (:handle (current-buffer))]
     (prune-left-in-insert!)
     (if (#{:insert :replace} m)
       (do (if save?
             (swap! left-in-insert assoc h {:cursor (cursor) :mode m})
             (swap! left-in-insert dissoc h))
           (feed-keys "<Esc>"))
       (swap! left-in-insert dissoc h))
     (go)
     (if restore?
       (resume-insert!)
       (swap! left-in-insert dissoc (:handle (current-buffer)))))))

(defn select-window!
  ([i]
   (if (= i (window))
     nil
     (switch-window! #(select-window-raw! i))))
  ([i opt]
   (if (= :raw opt)
     (select-window-raw! i)
     (select-window! i))))
