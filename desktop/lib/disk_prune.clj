;; disk-prune's rules (T458): which caches to free and when. Each rule names
;; places by glob under HOME and frees an entry when it is idle and, for a cap,
;; over size. facts measures them; plan is pure over the facts; apply! acts.
(ns disk-prune
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(def gb 1000000000)
(def mb 1000000)

(def rules
  "Each rule: :globs under HOME, :idle-days nothing in it changed for (:shallow
  looks at the entry and its children, :deep at every file, :git at the last
  fetch), and either :cap (wipe the contents but :keep children when over it)
  or :min-bytes (delete the entry when at least that big)."
  ;; Sizes are du's, before btrfs compression: a 4 GB Zig cache holds about 1 GB of disk.
  [{:id :zig :why "Zig build cache over 4 GB; the next build rebuilds what it needs"
    :globs [".cache/zig" ".cache/*/*/.zig-cache" "projects/*/.zig-cache"
            ".local/share/varv/super/workspaces/*/.zig-cache"
            ".local/share/bbh/super/workspaces/*/.zig-cache"]
    :cap (* 4 gb) :idle-days 1/12 :idle :shallow :keep #{"p"}}
   {:id :npm :why "npm's cache over 1 GB; npm never evicts"
    :globs [".npm/_cacache"] :cap gb :idle-days 1 :idle :shallow}
   {:id :idle-cache :why "a ~/.cache entry nothing touched in 30 days"
    :globs [".cache/*"] :idle-days 30 :idle :deep :min-bytes (* 10 mb)
    ;; Slow to rebuild or not a cache, whatever the age; the others have rules.
    :except #{"guix" "checkouts" "zig" "tern" "wallpaper-backup"}}
   {:id :checkout :why "a librarian checkout not fetched in 60 days; librarian clones it again"
    :globs [".cache/checkouts/*/*/*"] :idle-days 60 :idle :git :min-bytes 0}])

(defn- newest-shallow [path]
  (reduce max (fs/file-time->millis (fs/last-modified-time path))
          (map #(fs/file-time->millis (fs/last-modified-time %))
               (try (fs/list-dir path) (catch Exception _ [])))))

(defn idle?
  "Whether nothing at PATH changed after CUTOFF-MS, as RULE's :idle reads it."
  [rule path cutoff-ms]
  (case (:idle rule)
    :shallow (< (newest-shallow path) cutoff-ms)
    :git (let [f (some #(when (fs/exists? %) %) [(fs/path path ".git" "FETCH_HEAD") (fs/path path ".git" "HEAD") (fs/path path)])]
           (< (fs/file-time->millis (fs/last-modified-time f)) cutoff-ms))
    :deep (let [r (p/sh {:continue true} "find" (str path) "-xdev" "-newermt" (str "@" (quot cutoff-ms 1000)) "-print" "-quit")]
            (and (zero? (:exit r)) (str/blank? (:out r))))))

(defn bytes-on-disk [path]
  (let [r (p/sh "du" "-sx" "--block-size=1" (str path))]
    (or (some-> (re-find #"^\d+" (:out r)) parse-long) 0)))

(defn facts
  "Every entry RULES name under HOME: {:rule :path :bytes :idle?} at NOW-MS.
  Bytes are measured only for idle entries."
  [home rules now-ms]
  (vec (for [{:keys [globs except idle-days] :as rule} rules
             g globs
             path (sort (map str (fs/glob home g {:hidden true})))
             :when (and (fs/directory? path {:nofollow-links true})
                        (not (contains? except (fs/file-name path))))
             :let [idle (idle? rule path (- now-ms (long (* idle-days 24 3600 1000))))]]
         {:rule (:id rule) :path path :idle? idle :bytes (if idle (bytes-on-disk path) 0)})))

(defn plan
  "What to free among FACTS under RULES: [{:path :rule :action :bytes :why}],
  :wipe (the contents, but the rule's :keep) or :delete (the entry)."
  [rules facts]
  (let [by-id (into {} (map (juxt :id identity)) rules)]
    (vec (for [{:keys [rule path bytes idle?]} facts
               :let [{:keys [cap min-bytes why]} (by-id rule)]
               :when (and idle? (if cap (> bytes cap) (>= bytes min-bytes)))]
           {:path path :rule rule :bytes bytes :why why :action (if cap :wipe :delete)}))))

(defn apply!
  "Carry out one planned STEP under RULES; returns the step, with :error on failure."
  [rules {:keys [path rule action] :as step}]
  (let [keep (:keep (first (filter #(= rule (:id %)) rules)))]
    (try
      (case action
        :delete (fs/delete-tree path)
        :wipe (doseq [c (fs/list-dir path) :when (not (contains? keep (fs/file-name c)))]
                (if (fs/directory? c {:nofollow-links true}) (fs/delete-tree c) (fs/delete c))))
      step
      (catch Exception e (assoc step :error (ex-message e))))))
