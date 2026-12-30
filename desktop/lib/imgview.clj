(ns imgview
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(def usage
  "imgview [--wait] [--title TEXT] [--no-siblings] FILE...

Show images (PNG, JPEG, WebP) in segel's glass viewer. One FILE also brings the
other images of its folder, for n and p to step through; a folder shows its images.

  --wait         return when the viewer closes
  --title TEXT   show TEXT in place of the file name
  --no-siblings  leave out the rest of the folder")

(def extensions #{"png" "jpg" "jpeg" "webp"})

(def request-bytes
  "What the paths of one request may take: segel refuses a request over 64 KB,
  and the rest of it (a title, the form around them) needs a little room."
  60000)

(defn image? [path]
  (contains? extensions (some-> (fs/extension path) str/lower-case)))

(defn parse-args
  "The CLI's ARGS as {:paths [...] :siblings? bool :wait? bool :title text},
  {:help? true} or {:error message}."
  [args]
  (loop [[a & more] args, opts {:paths [] :siblings? true :wait? false}]
    (cond
      (nil? a) (if (seq (:paths opts)) opts {:error "no image given"})
      (= a "--") (recur nil (update opts :paths into more))
      (#{"-h" "--help"} a) {:help? true}
      (= a "--wait") (recur more (assoc opts :wait? true))
      (= a "--no-siblings") (recur more (assoc opts :siblings? false))
      (= a "--title") (if more
                        (recur (rest more) (assoc opts :title (first more)))
                        {:error "--title needs a text"})
      (and (str/starts-with? a "-") (not= a "-")) {:error (str "unknown option " a)}
      (= a "") {:error "an image path is empty"}
      :else (recur more (update opts :paths conj a)))))

(defn- by-name [paths]
  (sort-by (juxt str/lower-case identity) paths))

(defn- images-in [dir]
  (->> (fs/list-dir dir)
       (filter #(and (image? %) (not (str/starts-with? (fs/file-name %) ".")) (fs/regular-file? %)))
       (map str)
       by-name))

(defn- problem [path]
  (cond
    (not (fs/exists? path)) "no such file"
    (not (fs/readable? path)) "not readable"
    (not (or (fs/directory? path) (fs/regular-file? path))) "not a regular file"))

(defn resolve-images
  "The images to show for PATHS seen from CWD, as {:paths [...] :index i} with
  absolute paths, or {:error message}. A folder stands for its images. A lone
  file is shown whatever its name says, among the other images of its folder
  when SIBLINGS?."
  [{:keys [paths siblings?]} cwd]
  (let [full (mapv #(str (fs/normalize (fs/path cwd %))) paths)
        [file & others] full]
    (if-let [bad (first (filter problem full))]
      {:error (str bad ": " (problem bad))}
      (try
        (let [shown (if (and siblings? (not others) (not (fs/directory? file)))
                      (vec (by-name (into #{file} (images-in (fs/parent file)))))
                      (vec (mapcat #(if (fs/directory? %) (images-in %) [%]) full)))]
          (if (seq shown)
            {:paths shown :index (if others 0 (max 0 (.indexOf ^java.util.List shown file)))}
            {:error (str (str/join ", " full) ": no PNG, JPEG or WebP images there")}))
        (catch java.io.IOException e
          {:error (str "cannot list " (or (ex-message e) "the folder"))})))))

(defn- cost [path]
  (inc (alength (.getBytes ^String (pr-str path) "UTF-8"))))

(defn fit-request
  "IMAGES ({:paths :index}) cut to the run around :index whose paths take at
  most LIMIT bytes in a request. The one at :index always stays."
  [{:keys [paths index]} limit]
  (let [n (count paths)]
    (loop [lo index, hi (inc index), left (- limit (cost (nth paths index))), turn 0]
      (let [up? (and (< hi n) (<= (cost (nth paths hi)) left))
            down? (and (pos? lo) (<= (cost (nth paths (dec lo))) left))]
        (cond
          (and up? (or (even? turn) (not down?))) (recur lo (inc hi) (- left (cost (nth paths hi))) (inc turn))
          down? (recur (dec lo) hi (- left (cost (nth paths (dec lo)))) (inc turn))
          :else {:paths (subvec paths lo hi) :index (- index lo)})))))

(defn request
  "The form to send segel: with WAIT? it answers when the viewer closes, otherwise when the first image shows (or fails)."
  [images {:keys [title wait?]}]
  (let [m (cond-> images title (assoc :title title))]
    [:request {:op :image-view :args (cond-> m (not wait?) (assoc :detach? true))}]))
