(ns varv.web.markdown
  "Markdown to hiccup. A transcript carries text from anywhere, and the page can
  drive an agent, so nothing here ever produces raw HTML, and only http links do
  anything."
  (:require [clojure.string :as str]))

(def ^:private path-re
  "An absolute or home path, /a/b or ~/a, at the start or after a space or an
  opening bracket or quote, which the token keeps, so not the end of a word or
  URL (and/or). Not a lookbehind: Safari before 16.4 cannot parse one."
  "(?:^|[\\s(\\[{\"'])~?/[\\w.@+~-]+(?:/[\\w.@+~-]*)*")

(def ^:private path-full-re (re-pattern (str "^" path-re "$")))
(def ^:private path-exact-re (re-pattern path-re))
(def ^:private inline-token-str
  (str "`[^`]+`|\\*\\*[^*]+\\*\\*|\\[[^\\]]+\\]\\(https?://[^)\\s]+\\)|https?://[^\\s)>]+|\\b[TW]\\d+\\b|" path-re))
(def ^:private inline-token (re-pattern inline-token-str))

(defn- link [href text]
  [:a {:href href :target "_blank" :rel "noopener noreferrer"} text])

(defn- ref-link
  [id]
  [:a.ref {:href (if (str/starts-with? id "T") (str "#" id) (str "#s/super-" id))} id])

(defn- path-node
  [path]
  (if (and (str/starts-with? path "/") (str/ends-with? path ".html"))
    [:a.ref.path {:href (str "#doc/" #?(:cljs (js/encodeURIComponent path) :clj (java.net.URLEncoder/encode path "UTF-8")))} path]
    [:span.path path]))

(defn- trailing
  [t]
  (let [[_ body trail] (re-matches #"^([\s\S]*?)([.,;:!?]*)$" t)]
    [body trail]))

(defn- token-nodes
  [t]
  (cond (re-matches path-full-re t)
        (let [[_ lead path] (re-matches #"^([^~/]?)([\s\S]*)$" t)
              [path trail] (trailing path)]
          (cond-> (if (seq lead) [lead] []) true (conj (path-node path)) (seq trail) (conj trail)))
        (str/starts-with? t "`") (let [code (subs t 1 (dec (count t)))]
                                   [(if (re-matches path-exact-re code) [:code.path code] [:code code])])
        (str/starts-with? t "**") [[:strong (subs t 2 (- (count t) 2))]]
        (str/starts-with? t "[") (let [[_ text href] (re-matches #"\[([\s\S]+)\]\(([\s\S]+)\)" t)] [(link href text)])
        (re-matches #"[TW]\d+" t) [(ref-link t)]
        :else (let [[url trail] (trailing t)]
                (cond-> [(link url url)] (seq trail) (conj trail)))))

(defn inline
  "S with its code spans, bold and links as hiccup, as a vector of children.
  Single-pass O(N) scan with precompiled regexes."
  [s]
  (let [s (or s "")
        n (count s)
        add (fn [out node]
              (if (and (string? node) (string? (peek out)))
                (conj (pop out) (str (peek out) node))
                (conj out node)))]
    #?(:clj
       (let [m (re-matcher inline-token s)]
         (loop [pos 0 out []]
           (if (.find m pos)
             (let [at (.start m)
                   end (.end m)
                   t (.group m)]
               (recur end
                      (reduce add (cond-> out (> at pos) (add (subs s pos at))) (token-nodes t))))
             (cond-> out (< pos n) (add (subs s pos n))))))
       :cljs
       (let [re (js/RegExp. inline-token-str "g")]
         (loop [pos 0 out []]
           (set! (.-lastIndex re) pos)
           (if-let [m (.exec re s)]
             (let [at (.-index m)
                   t (aget m 0)
                   end (+ at (count t))]
               (recur end
                      (reduce add (cond-> out (> at pos) (add (subs s pos at))) (token-nodes t))))
             (cond-> out (< pos n) (add (subs s pos n)))))))))

(defn- rule? [line]
  (and (str/includes? line "-") (re-matches #"\s*\|?[\s:|-]+\|?\s*" line)))

(defn- cells [line]
  (mapv str/trim (-> (str/trim line) (str/replace #"^\||\|$" "") (str/split #"\|" -1))))

(defn- list-item [line]
  (re-matches #"\s*(?:[-*+]|(\d+)[.)])\s+(.*)" line))

(defn- block-start? [lines]
  (let [[line following] lines]
    (or (str/starts-with? line "```")
        (re-matches #"#{1,6}\s.*" line)
        (str/starts-with? line ">")
        (list-item line)
        (and following (str/includes? line "|") (rule? following)))))

(defn- take-block
  [pred lines]
  (let [n (count (take-while pred lines))]
    [(subvec lines 0 n) (subvec lines n)]))

(defn- fence [highlight lines]
  (let [lang (str/trim (subs (first lines) 3))
        [body more] (take-block #(not (str/starts-with? % "```")) (subvec lines 1))]
    [[:pre (into [:code] (highlight lang (str/join "\n" body)))]
     (if (seq more) (subvec more 1) more)]))

(defn- table [lines]
  (let [[rows more] (take-block #(str/includes? % "|") (subvec lines 2))
        row (fn [tag line] (into [:tr] (map (fn [cell] (into [tag] (inline cell)))) (cells line)))]
    [[:div.table [:table [:thead (row :th (first lines))]
                  (into [:tbody] (map #(row :td %)) rows)]]
     more]))

(defn- item-lines [lines]
  (take-block #(or (list-item %) (re-matches #"\s+\S.*" %)) lines))

(defn- items [lines]
  (let [[block more] (item-lines lines)
        ordered? (second (list-item (first block)))
        grouped (reduce (fn [groups line]
                          (if-let [[_ _ text] (list-item line)]
                            (conj groups text)
                            (conj (pop groups) (str (peek groups) " " (str/trim line)))))
                        [] block)]
    [(into [(if ordered? :ol :ul)] (map (fn [text] (into [:li] (inline text)))) grouped) more]))

(defn- quoted [lines]
  (let [[block more] (take-block #(str/starts-with? % ">") lines)]
    [(into [:blockquote] (inline (str/join " " (map #(str/trim (subs % 1)) block)))) more]))

(defn- paragraph [lines]
  (let [ends? (fn [[line :as ls]] (or (str/blank? line) (block-start? ls)))
        n (inc (count (take-while #(not (ends? (subvec lines %))) (range 1 (count lines)))))]
    [(into [:p] (inline (str/join "\n" (subvec lines 0 n)))) (subvec lines n)]))

(defn- block [highlight [line following :as lines]]
  (cond (str/starts-with? line "```") (fence highlight lines)
        (re-matches #"#{1,6}\s.*" line) [(into [:h3] (inline (str/replace line #"^#+\s+" ""))) (subvec lines 1)]
        (str/starts-with? line ">") (quoted lines)
        (list-item line) (items lines)
        (and following (str/includes? line "|") (rule? following)) (table lines)
        :else (paragraph lines)))

(defn render
  "TEXT's Markdown as a vector of hiccup blocks. HIGHLIGHT turns a fence's language
  and code into the children of its code element."
  ([text] (render text (fn [_ code] [code])))
  ([text highlight]
   (loop [lines (vec (str/split-lines (str text))) out []]
     (cond (empty? lines) out
           (str/blank? (first lines)) (recur (subvec lines 1) out)
           :else (let [[hiccup more] (block highlight lines)]
                   (recur more (conj out hiccup)))))))
