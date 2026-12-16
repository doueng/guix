(ns updates.pins
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [edamame.core :as edamame]))

(def pins-filename "pins.lock")

(def header
  ";; External package, override, and vendored pins managed by desktop/bin/updates.
;; Read natively by Guile (engstrand packages pins) and Babashka (updates.pins).
;; Keep pure s-expressions (lists, symbols, strings) so both readers parse it directly.
")

(defn write-atomic! [path content]
  (let [p (fs/path path)
        parent (fs/parent p)
        tmp (str path ".tmp." (.pid (java.lang.ProcessHandle/current)) "." (System/nanoTime))]
    (when parent (fs/create-dirs parent))
    (try
      (spit tmp content)
      (fs/move tmp path {:replace-existing true :atomic-move true})
      (catch Exception e
        (fs/delete-if-exists tmp)
        (throw e)))))

(defn- fields->map [pairs]
  (reduce (fn [m form]
            (let [[k & vs] form]
              (assoc m (keyword (name k)) (if (= 1 (count vs)) (first vs) (vec vs)))))
          {}
          pairs))

(defn- parse-check [form]
  (when (seq? form)
    (let [[kind & body] form]
      (assoc (fields->map body) :type (keyword (name kind))))))

(defn- sym-or-str [v]
  (cond (symbol? v) (name v)
        (keyword? v) (name v)
        :else v))

(defn- parse-package [fields]
  (let [m (fields->map fields)
        pkg-name (:name m)
        rebuild (let [r (:rebuild m)]
                  (cond (vector? r) r
                        (string? r) [r]
                        :else ["home"]))]
    (cond-> {:kind :package
             :name pkg-name
             :version (:version m)
             :hash (:hash m)
             :apply (if (= 'manual (:apply m)) :manual :pin)
             :hash-mode (if (= 'source (:hash-mode m)) :source :url)
             :rebuild rebuild}
      (:commit m) (assoc :commit (:commit m))
      (:build m) (assoc :build (:build m))
      (:channel m) (assoc :channel (:channel m))
      (:module m) (assoc :module (pr-str (:module m)))
      (:var m) (assoc :var (sym-or-str (:var m)))
      (:check m) (assoc :check (parse-check (:check m))))))

(defn- parse-override [fields]
  (let [m (fields->map fields)]
    {:kind :override
     :name (:name m)
     :version (:version m)
     :hash (:hash m)
     :repo (:repo m)
     :module (pr-str (:module m))
     :var (sym-or-str (:var m))}))

(defn- parse-vendored [fields]
  (let [m (fields->map fields)]
    (cond-> {:kind :vendored
             :dir (:dir m)
             :name (fs/file-name (:dir m))
             :repo (:repo m)
             :commit (:commit m)
             :apply (if (= 'manual (:apply m)) :manual :merge)}
      (:path m) (assoc :path (:path m)))))

(defn parse-pins [text]
  (let [forms (edn/read-string (str "[" text "]"))]
    (reduce (fn [acc form]
              (let [[head & body] form]
                (case head
                  package (update acc :packages conj (parse-package body))
                  override (update acc :overrides conj (parse-override body))
                  vendored (update acc :vendored conj (parse-vendored body))
                  (throw (ex-info (str "pins.lock: unknown entry kind " head) {:form form})))))
            {:packages [] :overrides [] :vendored []}
            forms)))

(defn read-pins [file]
  (parse-pins (slurp (str file))))

(defn- q [s] (pr-str (str s)))

(defn- render-check [{:keys [type] :as check}]
  (case type
    :github-release
    (str "(github-release (repo " (q (:repo check)) ") (prefix " (q (or (:prefix check) "")) "))")
    :git-head
    (str "(git-head (url " (q (:url check)) ")"
         (when (:branch check) (str " (branch " (q (:branch check)) ")"))
         ")")
    :npm
    (str "(npm (package " (q (:package check)) "))")
    :json-manifest
    (let [lines (cond-> [(str "           (url " (q (:url check)) ")")
                         (str "           (format " (q (:format check)) ")")]
                  (:artifact check) (conj (str "           (artifact " (q (:artifact check)) ")"))
                  (:changelog check) (conj (str "           (changelog " (q (:changelog check)) ")")))]
      (str "(json-manifest\n" (str/join "\n" lines) ")"))
    (throw (ex-info (str "pins.lock: unsupported check type " type) {:check check}))))

(defn- render-package [p]
  (let [lines (cond-> [(str "  (name " (q (:name p)) ")")]
                (:channel p) (conj (str "  (channel " (q (:channel p)) ")"))
                (:version p) (conj (str "  (version " (q (:version p)) ")"))
                (:build p) (conj (str "  (build " (q (:build p)) ")"))
                (:commit p) (conj (str "  (commit " (q (:commit p)) ")"))
                (:hash p) (conj (str "  (hash " (q (:hash p)) ")"))
                (:module p) (conj (str "  (module " (:module p) ")"))
                (:var p) (conj (str "  (var " (:var p) ")"))
                (:check p) (conj (str "  (check " (render-check (:check p)) ")"))
                (= :manual (:apply p)) (conj "  (apply manual)")
                (= :source (:hash-mode p)) (conj "  (hash-mode source)")
                (seq (:rebuild p)) (conj (str "  (rebuild " (str/join " " (map q (:rebuild p))) ")")))]
    (str "(package\n" (str/join "\n" lines) ")\n")))

(defn- render-override [o]
  (str "(override\n"
       "  (name " (q (:name o)) ")\n"
       "  (version " (q (:version o)) ")\n"
       "  (hash " (q (:hash o)) ")\n"
       "  (repo " (q (:repo o)) ")\n"
       "  (module " (:module o) ")\n"
       "  (var " (:var o) "))\n"))

(defn- render-vendored [v]
  (let [lines (cond-> [(str "  (dir " (q (:dir v)) ")")
                       (str "  (repo " (q (:repo v)) ")")]
                (:path v) (conj (str "  (path " (q (:path v)) ")"))
                (:commit v) (conj (str "  (commit " (q (:commit v)) ")"))
                (= :manual (:apply v)) (conj "  (apply manual)"))]
    (str "(vendored\n" (str/join "\n" lines) ")\n")))

(defn render-pins [{:keys [packages overrides vendored]}]
  (str header
       "\n"
       (str/join "\n"
                 (concat
                  (map render-package (sort-by :name packages))
                  (map render-override (sort-by :name overrides))
                  (map render-vendored (sort-by :dir vendored))))))

(defn write-pins! [file pins]
  (write-atomic! file (render-pins pins)))

(defn update-package [pins pkg-name f]
  (update pins :packages
          (fn [ps]
            (mapv #(if (= pkg-name (:name %)) (f %) %) ps))))

(defn update-override [pins ov-name f]
  (update pins :overrides
          (fn [os]
            (mapv #(if (= ov-name (:name %)) (f %) %) os))))

(defn add-override [pins override]
  (when (some #(= (:name override) (:name %)) (:overrides pins))
    (throw (ex-info (str (:name override) " is already an override in pins.lock") {:name (:name override)})))
  (update pins :overrides conj (assoc override :kind :override)))

(defn remove-overrides [pins names]
  (let [drop? (set names)]
    (update pins :overrides (fn [os] (vec (remove #(drop? (:name %)) os))))))

(defn update-vendored [pins dir f]
  (update pins :vendored
          (fn [vs]
            (mapv #(if (= dir (:dir %)) (f %) %) vs))))

;; --- channels.scm s-exp parsing and scoped commit bumping ---

(defn- line-offsets [text]
  (let [lines (str/split text #"\n" -1)]
    (vec (reductions (fn [off line] (+ off (count line) 1)) 0 lines))))

(defn- pos->offset [offsets row col]
  (+ (nth offsets (dec row)) (dec col)))

(defn- unwrap-quote [form]
  (if (and (seq? form) (= 'quote (first form))) (second form) form))

(defn- channel-forms [text]
  (let [parsed (edamame/parse-string-all text {:all true :quote true :location? seq?})]
    (->> (tree-seq coll? seq parsed)
         (filter #(and (seq? %) (= 'channel (first %)))))))

(defn parse-channels [text]
  (for [ch (channel-forms text)
        :let [fields (into {} (for [f (rest ch) :when (and (seq? f) (symbol? (first f)))]
                                [(first f) (second f)]))
              cname (some-> (get fields 'name) unwrap-quote name)
              url (get fields 'url)
              branch (or (get fields 'branch) "master")
              commit (get fields 'commit)]
        :when (and cname url commit)]
    {:name cname :url url :branch branch :commit commit :current commit :meta (meta ch)}))

(defn bump-channels
  "Replace (commit \"<old>\") -> (commit \"<new>\") scoped strictly to each
  matching (channel (name '<name>) ...) form in channels.scm."
  [text items]
  (let [by-name (into {} (for [{:keys [name latest]} items :when latest] [name latest]))
        offsets (line-offsets text)
        edits (->> (channel-forms text)
                   (keep (fn [ch]
                           (let [fields (into {} (for [f (rest ch) :when (and (seq? f) (symbol? (first f)))]
                                                   [(first f) f]))
                                 cname (some-> (second (get fields 'name)) unwrap-quote name)
                                 commit-form (get fields 'commit)
                                 new-commit (get by-name cname)]
                             (when (and new-commit commit-form (not= new-commit (second commit-form)))
                               (let [{:keys [row col end-row end-col]} (meta commit-form)]
                                 {:start (pos->offset offsets row col)
                                  :end (pos->offset offsets end-row end-col)
                                  :replacement (str "(commit " (q new-commit) ")")}))))))]
    (reduce (fn [s {:keys [start end replacement]}]
              (str (subs s 0 start) replacement (subs s end)))
            text
            (reverse (sort-by :start edits)))))
