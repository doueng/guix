(ns varv.outline
  "Compact, single-pass structural outlines with line numbers for Zig, Clojure,
  Malm, and fallback text/code files. Pure functions over source strings so
  Workers can map public APIs, struct fields, contracts, and line offsets in
  one call instead of paging with read-lines or hand-writing definition greps."
  (:require [clojure.string :as str]))

(def default-max-entries 120)
(def default-max-chars 3800)

(defn detect-lang
  "Map a file path's extension to a language keyword."
  [path]
  (let [p (str/lower-case (str path))
        ext (second (re-find #"\.([^./]+)$" p))]
    (case ext
      "zig" :zig
      ("clj" "cljs" "cljc" "bb" "edn") (if (= ext "edn") :edn :clojure)
      "malm" :malm
      "scm" :scheme
      "py" :python
      "swift" :swift
      ("ts" "tsx" "js" "jsx" "mjs" "cjs") :js
      ("c" "h" "cpp" "hpp" "cc") :c
      ("md" "markdown") :markdown
      ("sh" "bash") :shell
      :text)))

(defn- collapse-ws [s]
  (-> (str/trim (or s ""))
      (str/replace #"\s+" " ")))

(defn- clip-str [s n]
  (let [s (or s "")]
    (if (> (count s) n)
      (str (subs s 0 (max 0 (- n 1))) "…")
      s)))

(defn- split-lines-vec [text]
  (let [ls (str/split (or text "") #"\r?\n" -1)]
    (if (= "" (peek ls)) (pop ls) ls)))

;; ---------------------------------------------------------------------------
;; Zig outline (brace- and comment/string-aware scanner)
;; ---------------------------------------------------------------------------

(defn- zig-strip-comment-and-track
  "Scan a single Zig line using a single native regex pass over comments,
  strings/chars, and braces. Returns {:code stripped-line :delta brace-delta}."
  [line]
  (let [stripped (str/replace line #"//.*|\\\\.*|\"(?:\\.|[^\"\\])*\"|'(?:\\.|[^'\\])*'"
                              (fn [m]
                                (let [c (.charAt ^String m 0)]
                                  (if (or (= c \") (= c \')) (str c c) ""))))
        opens (count (re-seq #"\{" stripped))
        closes (count (re-seq #"\}" stripped))]
    {:code stripped :delta (- opens closes)}))

(defn- zig-collect-sig
  "Join consecutive lines starting at idx until `{` or `;` (outside comments/strings)
  or max-span lines, returning the single-line collapsed signature before `{`."
  [lines idx max-span]
  (let [limit (min (count lines) (+ idx max-span))
        raw-sig (loop [i idx parts []]
                  (if (>= i limit)
                    (collapse-ws (str/join " " parts))
                    (let [raw (nth lines i)
                          trimmed (str/trim (first (str/split raw #"//" 2)))
                          brace-pos (str/index-of trimmed "{")
                          semi-pos (str/index-of trimmed ";")]
                      (cond
                        (and brace-pos (or (nil? semi-pos) (< brace-pos semi-pos)))
                        (collapse-ws (str/join " " (conj parts (subs trimmed 0 brace-pos))))

                        semi-pos
                        (collapse-ws (str/join " " (conj parts (subs trimmed 0 semi-pos))))

                        :else
                        (recur (inc i) (conj parts trimmed))))))]
    (-> raw-sig
        (str/replace #"\(\s+" "(")
        (str/replace #",\s*\)" ")")
        (str/replace #"\s+\)" ")"))))

(defn- zig-extract-fields
  "Extract compact field/variant summaries from the body of a container starting
  after opening line `start-idx` at container body depth 1."
  [lines start-idx]
  (let [n (count lines)]
    (loop [i (inc start-idx) depth 1 pdepth 0 fields []]
      (if (or (>= i n) (<= depth 0) (>= (count fields) 14))
        fields
        (let [raw (nth lines i)
              trimmed (str/trim raw)
              {:keys [code delta]} (zig-strip-comment-and-track raw)
              code-tr (str/trim code)
              next-depth (+ depth delta)
              pdelta (- (count (re-seq #"\(" code)) (count (re-seq #"\)" code)))
              next-pdepth (max 0 (+ pdepth pdelta))]
          (cond
            (<= next-depth 0) fields
            (or (not= depth 1) (pos? pdepth)) (recur (inc i) next-depth next-pdepth fields)
            (or (str/blank? code-tr)
                (str/starts-with? trimmed "//")
                (re-find #"^(?:pub\s+)?(?:export\s+|extern\s+|inline\s+)?(?:fn|const|var|test|comptime|usingnamespace)\b" code-tr))
            (recur (inc i) next-depth next-pdepth fields)
            ;; struct/union field: `name: Type` or enum variant: `name,` or `name = 0,`
            :else
            (let [cleaned (-> (first (str/split trimmed #"//" 2))
                              (str/replace #"\s*=.*$" "")
                              (str/replace #",\s*$" "")
                              collapse-ws)]
              (if (and (seq cleaned)
                       (re-matches #"[A-Za-z_@][A-Za-z0-9_@\"']*(?:\s*:\s*.+)?" cleaned)
                       (not (str/includes? cleaned "{"))
                       (not (str/includes? cleaned "}")))
                (recur (inc i) next-depth next-pdepth (conj fields (clip-str cleaned 36)))
                (recur (inc i) next-depth next-pdepth fields)))))))))

(defn- format-zig-fields [fields]
  (when (seq fields)
    (let [shown (take 10 fields)
          extra (- (count fields) (count shown))]
      (str " {" (str/join ", " shown) (when (pos? extra) (str ", +" extra)) "}"))))

(defn outline-zig
  [text {:keys [all]}]
  (let [lines (split-lines-vec text)
        n (count lines)]
    (loop [i 0
           depth 0
           container nil
           imports []
           entries []
           tests []]
      (if (>= i n)
        {:lang :zig
         :lines n
         :imports imports
         :entries entries
         :tests tests}
        (let [raw (nth lines i)
              trimmed (str/trim raw)
              {:keys [code delta]} (zig-strip-comment-and-track raw)
              code-tr (str/trim code)
              next-depth (max 0 (+ depth delta))
              line-no (inc i)
              container' (when (and container (> next-depth (:depth container))) container)]
          (cond
            (or (str/blank? code-tr) (str/starts-with? trimmed "//"))
            (recur (inc i) next-depth container' imports entries tests)

            ;; Depth 0: @import binding
            (and (zero? depth)
                 (re-find #"^(?:pub\s+)?const\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*@import\(\"([^\"]+)\"\)" trimmed))
            (let [[_ pub? nm target] (re-find #"^(pub\s+)?const\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*@import\(\"([^\"]+)\"\)" trimmed)
                  lbl (if (= nm (str/replace target #"\.zig$" ""))
                        (str (when pub? "pub ") target)
                        (str (when pub? "pub ") nm "=" target))]
              (recur (inc i) next-depth nil (conj imports lbl) entries tests))

            ;; Depth 0: test block
            (and (zero? depth) (re-find #"^test\b" code-tr))
            (let [tname (or (second (re-find #"^test\s+\"([^\"]+)\"" trimmed)) "(anon)")]
              (recur (inc i) next-depth nil imports
                     (cond-> entries all (conj {:line line-no :text (str "test " (pr-str (clip-str tname 60)))}))
                     (conj tests {:line line-no :name tname})))

            ;; Depth 0: container declaration (struct / enum / union / error)
            (and (zero? depth)
                 (re-find #"^(?:pub\s+)?const\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(?:(?:packed|extern)\s+)?(?:struct|enum|union|error)\b" code-tr))
            (let [[_ pub? nm kind] (re-find #"^(pub\s+)?const\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*((?:(?:packed|extern)\s+)?(?:struct|enum|union|error)(?:\([^)]*\))?)" trimmed)
                  fields (when (pos? delta) (zig-extract-fields lines i))
                  inline-body (when (zero? delta)
                                (when-let [[_ b] (re-find #"\{([^}]*)\}" trimmed)]
                                  (str " {" (clip-str (collapse-ws b) 70) "}")))
                  sig (str (when pub? "pub ") "const " nm " = " (or kind "type")
                           (or (format-zig-fields fields) inline-body ""))]
              (recur (inc i) next-depth
                     (when (pos? delta) {:depth depth :name nm})
                     imports
                     (conj entries {:line line-no :text (clip-str sig 140)})
                     tests))

            ;; Depth 0: top-level fn
            (and (zero? depth)
                 (re-find #"^(?:pub\s+)?(?:export\s+|extern\s+(?:\"[^\"]*\"\s+)?|inline\s+)?fn\s+" code-tr))
            (let [sig (zig-collect-sig lines i 8)]
              (recur (inc i) next-depth nil imports
                     (conj entries {:line line-no :text (clip-str sig 130)})
                     tests))

            ;; Depth 0: top-level pub/non-pub const or var (aliases, error sets, constants)
            (and (zero? depth)
                 (re-find #"^(?:pub\s+)?(?:const|var)\s+[A-Za-z_][A-Za-z0-9_]*" code-tr))
            (let [sig (zig-collect-sig lines i 3)]
              (recur (inc i) next-depth container' imports
                     (conj entries {:line line-no :text (clip-str sig 110)})
                     tests))

            ;; Depth 1 inside a named container: methods and pub const/type members
            (and (= depth 1) container
                 (re-find #"^(?:pub\s+)?(?:export\s+|extern\s+(?:\"[^\"]*\"\s+)?|inline\s+)?fn\s+" code-tr))
            (let [sig (zig-collect-sig lines i 8)]
              (recur (inc i) next-depth container' imports
                     (conj entries {:line line-no :text (str "  " (clip-str sig 128))})
                     tests))

            (and (= depth 1) container
                 (re-find #"^pub\s+const\s+[A-Za-z_][A-Za-z0-9_]*" code-tr))
            (let [sig (zig-collect-sig lines i 3)]
              (recur (inc i) next-depth container' imports
                     (conj entries {:line line-no :text (str "  " (clip-str sig 108))})
                     tests))

            :else
            (recur (inc i) next-depth container' imports entries tests)))))))

;; ---------------------------------------------------------------------------
;; S-expression top-level splitter (Malm + fallback for Clojure/Scheme)
;; ---------------------------------------------------------------------------

(declare extract-balanced skip-ws-cmt)

(defn- top-level-sexprs
  "Split text into top-level balanced (...) forms as [{:line 1-based :text raw}],
  ignoring `;` comments, `\"...\"` string literals, and Clojure `\\x` char
  literals. Uses a native regex scanner over structural tokens for speed."
  [text]
  (let [lines (split-lines-vec text)]
    (loop [idx 0 depth 0 in-str? false start-idx nil acc []]
      (if (>= idx (count lines))
        (cond-> acc
          (some? start-idx)
          (conj {:line (inc start-idx)
                 :text (str/join "\n" (subvec lines start-idx (count lines)))}))
        (let [l (nth lines idx)
              toks (re-seq #"\\.|\"|;|\(|\)" l)
              [d' str?' started-here?]
              (reduce (fn [[d st? sh?] tok]
                        (cond
                          st? (if (= tok "\"") [d false sh?] [d true sh?])
                          (= tok "\"") [d true sh?]
                          (= tok ";") (reduced [d false sh?])
                          (str/starts-with? tok "\\") [d false sh?]
                          (= tok "(") [(inc d) false (or sh? (zero? d))]
                          (= tok ")") [(max 0 (dec d)) false sh?]
                          :else [d false sh?]))
                      [depth in-str? false]
                      toks)]
          (cond
            (and (zero? depth) (zero? d') (not str?') started-here?)
            (let [line-no (inc idx)
                  ln-len (count l)
                  one-line-forms
                  (loop [pos 0 out []]
                    (let [i (skip-ws-cmt l pos)]
                      (if (>= i ln-len)
                        out
                        (if (= (.charAt ^String l i) \()
                          (if-let [[sub nxt] (extract-balanced l i \( \))]
                            (recur nxt (conj out {:line line-no :text sub}))
                            (conj out {:line line-no :text (subs l i)}))
                          (recur (inc i) out)))))]
              (recur (inc idx) 0 false nil (into acc one-line-forms)))

            (and (zero? depth) (pos? d') started-here?)
            (recur (inc idx) d' str?' idx acc)

            (and (pos? depth) (zero? d') (not str?') (some? start-idx))
            (recur (inc idx) 0 false nil
                   (conj acc {:line (inc start-idx)
                              :text (str/join "\n" (subvec lines start-idx (inc idx)))}))

            :else
            (recur (inc idx) d' str?' start-idx acc)))))))

(defn- extract-balanced
  "Starting at `pos` (pointing at open-ch `(`, `[` or `{`), return [substring end-idx]
  or nil if not balanced."
  [s pos open-ch close-ch]
  (let [n (count s)]
    (when (and (< pos n) (= (.charAt ^String s pos) open-ch))
      (let [pat (case open-ch
                  \( #"\\.|\"|;|\n|\(|\)"
                  \[ #"\\.|\"|;|\n|\[|\]"
                  \{ #"\\.|\"|;|\n|\{|\}")
            open-s (str open-ch)
            close-s (str close-ch)
            sub (if (zero? pos) s (subs s pos))
            m (re-matcher pat sub)]
        (loop [depth 0 in-str? false in-cmt? false]
          (when (.find m)
            (let [tok (.group m)]
              (cond
                in-cmt? (recur depth false (not= tok "\n"))
                in-str? (if (= tok "\"") (recur depth false false) (recur depth true false))
                (= tok "\"") (recur depth true false)
                (= tok ";") (recur depth false true)
                (or (= tok "\n") (str/starts-with? tok "\\")) (recur depth false false)
                (= tok open-s) (recur (inc depth) false false)
                (= tok close-s) (if (= depth 1)
                                  (let [end (+ pos (.end m))]
                                    [(subs s pos end) end])
                                  (recur (dec depth) false false))
                :else (recur depth false false)))))))))

(defn- skip-ws-cmt [s pos]
  (let [n (count s)]
    (loop [i pos in-cmt? false]
      (if (>= i n)
        i
        (let [ch (.charAt ^String s i)]
          (cond
            in-cmt? (recur (inc i) (not= ch \newline))
            (= ch \;) (recur (inc i) true)
            (Character/isWhitespace ch) (recur (inc i) false)
            :else i))))))

(defn- next-sexpr-token
  "Read the next token/form (including ^meta prefixes) from `s` at `pos`, returning
  [token-string next-pos] with (> next-pos pos), or nil at end/closing delimiter."
  [s pos]
  (let [i (skip-ws-cmt s pos)
        n (count s)]
    (when (< i n)
      (let [ch (.charAt ^String s i)]
        (cond
          (#{\) \] \}} ch) nil
          (= ch \() (extract-balanced s i \( \))
          (= ch \[) (extract-balanced s i \[ \])
          (= ch \{) (extract-balanced s i \{ \})
          (= ch \") (loop [j (inc i) esc? false]
                      (when (< j n)
                        (let [c (.charAt ^String s j)]
                          (cond esc? (recur (inc j) false)
                                (= c \\) (recur (inc j) true)
                                (= c \") [(subs s i (inc j)) (inc j)]
                                :else (recur (inc j) false)))))
          (= ch \^) (let [[meta-tok m-end] (next-sexpr-token s (inc i))]
                      (if (and m-end (> m-end (inc i)))
                        [(str "^" meta-tok) m-end]
                        [(subs s i (inc i)) (inc i)]))
          (= ch \\) (let [end (min n (+ i 2))]
                      [(subs s i end) end])
          :else (loop [j i]
                  (if (or (>= j n)
                          (Character/isWhitespace (.charAt ^String s j))
                          (#{\( \) \[ \] \{ \} \; \"} (.charAt ^String s j)))
                    (when (> j i) [(subs s i j) j])
                    (recur (inc j)))))))))

(defn- form-tokens
  "Extract up to `limit` top-level child tokens inside a `(...)`/`[...]`/`{...}` string."
  [form-str limit]
  (let [inner-end (dec (count form-str))]
    (loop [pos 1 acc []]
      (if (or (>= (count acc) limit) (>= pos inner-end))
        acc
        (if-let [[tok nxt] (next-sexpr-token form-str pos)]
          (if (and (> nxt pos) (<= nxt inner-end))
            (recur nxt (conj acc tok))
            acc)
          acc)))))

;; ---------------------------------------------------------------------------
;; Malm outline
;; ---------------------------------------------------------------------------

(defn- malm-meta-and-name
  "Given tokens after the head (`defn`, `defconst`, etc.), collect leading `^...`
  tags and return [tags-str name-tok rest-tokens]."
  [toks]
  (loop [ts toks tags []]
    (if (and (seq ts) (str/starts-with? (first ts) "^"))
      (recur (rest ts) (conj tags (first ts)))
      [(when (seq tags) (str/join " " tags)) (first ts) (vec (rest ts))])))

(defn- malm-map-keys-summary
  "Given a `{...}` map literal string, extract compact contract/option summaries
  for `:invariant`, `:requires`, `:ensures`, `:methods`, `:state`, `:init`, `:actions`."
  [map-str]
  (when (and map-str (str/starts-with? map-str "{"))
    (let [toks (form-tokens map-str 40)
          m (into {} (map vec (partition 2 toks)))
          aks (when-let [a (get m ":actions")] (map first (partition 2 (form-tokens a 40))))
          mks (when-let [ms (get m ":methods")] (map first (partition 2 (form-tokens ms 60))))]
      (cond-> []
        (get m ":state") (conj (str ":state " (get m ":state")))
        (get m ":init") (conj (str ":init " (get m ":init")))
        (get m ":invariant") (conj (str ":invariant " (clip-str (collapse-ws (get m ":invariant")) 65)))
        (get m ":requires") (conj (str ":requires " (clip-str (collapse-ws (get m ":requires")) 65)))
        (get m ":ensures") (conj (str ":ensures " (clip-str (collapse-ws (get m ":ensures")) 65)))
        (seq aks) (conj (str ":actions [" (clip-str (str/join " " aks) 60) "]"))
        (seq mks) (conj (str ":methods [" (clip-str (str/join " " mks) 60) "]"))))))

(defn outline-malm
  [text _opts]
  (let [lines (split-lines-vec text)
        forms (top-level-sexprs text)]
    (loop [[{:keys [line text]} & more] forms
           imports []
           entries []]
      (if-not line
        {:lang :malm :lines (count lines) :imports imports :entries entries :tests []}
        (let [toks (form-tokens text 8)
              head (first toks)
              rst (vec (rest toks))]
          (case head
            "use"
            (let [path-tok (first rst)
                  as-idx (.indexOf rst ":as")
                  alias-tok (when (and (>= as-idx 0) (< (inc as-idx) (count rst))) (nth rst (inc as-idx)))]
              (recur more
                     (conj imports (str (when alias-tok (str alias-tok "=")) (str/replace (or path-tok "") "\"" "")))
                     entries))

            "ns"
            (let [ns-nm (first rst)
                  reqs (for [t (rest rst)
                             :when (str/starts-with? t "(:require")
                             r (rest (form-tokens t 30))]
                         (collapse-ws r))]
              (recur more
                     (into imports reqs)
                     (conj entries {:line line :text (str "ns " ns-nm)})))

            ("defn" "defn-")
            (let [[tags nm after] (malm-meta-and-name rst)
                  params (first after)
                  opt-map (when (and (second after) (str/starts-with? (second after) "{")) (second after))
                  contracts (malm-map-keys-summary opt-map)
                  sig (str head " " (when tags (str tags " ")) nm " " (collapse-ws params)
                           (when (seq contracts) (str "  {" (str/join " " contracts) "}")))]
              (recur more imports (conj entries {:line line :text (clip-str sig 150)})))

            "defstruct"
            (let [[_ nm after] (malm-meta-and-name rst)
                  fields (first after)
                  opt-map (when (and (second after) (str/starts-with? (second after) "{")) (second after))
                  opts-sum (malm-map-keys-summary opt-map)
                  sig (str "defstruct " nm " " (clip-str (collapse-ws fields) 75)
                           (when (seq opts-sum) (str "  {" (str/join " " opts-sum) "}")))]
              (recur more imports (conj entries {:line line :text (clip-str sig 155)})))

            "defmacro"
            (let [[_ nm after] (malm-meta-and-name rst)
                  params (first after)]
              (recur more imports (conj entries {:line line :text (clip-str (str "defmacro " nm " " (collapse-ws params)) 130)})))

            ("defenum" "defunion" "deferror" "defarray" "defconst" "defgeneric" "defuniform" "defcodec" "defnative" "defhotswap")
            (let [sig (collapse-ws (str/join " " (cons head (take 6 rst))))]
              (recur more imports (conj entries {:line line :text (clip-str sig 135)})))

            "defshader"
            (let [nm (first rst)
                  opt-map (second rst)
                  stage (when opt-map (second (re-find #":stage\s+(:\S+)" opt-map)))
                  sig (str "defshader " nm (when stage (str " " stage)))]
              (recur more imports (conj entries {:line line :text sig})))

            "defmachine"
            (let [nm (first rst)
                  opt-map (second rst)
                  summary (malm-map-keys-summary opt-map)
                  sig (str "defmachine " nm (when (seq summary) (str " {" (str/join " " summary) "}")))]
              (recur more imports (conj entries {:line line :text (clip-str sig 155)})))

            (recur more imports entries)))))))

;; ---------------------------------------------------------------------------
;; Clojure outline (fast top-level S-expr scanner)
;; ---------------------------------------------------------------------------

(defn- clj-skip-meta-and-name
  "Collect leading ^meta tokens before a symbol name; return [priv? name-str rest-toks]."
  [toks]
  (loop [ts toks priv? false]
    (let [t (first ts)]
      (cond
        (nil? t) [priv? nil []]
        (str/starts-with? t "^")
        (recur (rest ts) (or priv? (str/includes? t ":private")))
        :else [priv? t (vec (rest ts))]))))

(defn- clj-arglists-from-tokens
  "Extract compact arglists from remaining tokens after name in defn/defn-/defmacro."
  [toks]
  (let [ts (cond-> toks (and (seq toks) (str/starts-with? (first toks) "\"")) rest)
        ts (cond-> ts (and (seq ts) (str/starts-with? (first ts) "{")) rest)
        fst (first ts)]
    (cond
      (and fst (str/starts-with? fst "[")) (collapse-ws fst)
      (and fst (str/starts-with? fst "("))
      (->> ts
           (filter #(str/starts-with? % "("))
           (keep #(let [inner (form-tokens % 2)]
                    (when (and (seq inner) (str/starts-with? (first inner) "["))
                      (collapse-ws (first inner)))))
           (str/join " "))
      :else nil)))

(defn- clj-ns-requires-from-tokens
  [rst]
  (for [clause rst
        :when (str/starts-with? clause "(:require")
        spec (rest (form-tokens clause 40))]
    (if (str/starts-with? spec "[")
      (let [parts (form-tokens spec 12)
            ns-sym (first parts)
            as-idx (.indexOf parts ":as")
            al (when (and (>= as-idx 0) (< (inc as-idx) (count parts))) (nth parts (inc as-idx)))]
        (if al (str al "=" ns-sym) (str ns-sym)))
      (collapse-ws spec))))

(defn outline-clojure
  [text {:keys [all]}]
  (let [lines (split-lines-vec text)
        forms (top-level-sexprs text)]
    (loop [[{:keys [line text]} & more] forms
           imports []
           entries []
           tests []]
      (if-not line
        {:lang :clojure :lines (count lines) :imports imports :entries entries :tests tests}
        (let [head (first (form-tokens text 1))]
          (case head
            "ns"
            (let [rst (vec (rest (form-tokens text 20)))
                  [_ nm after] (clj-skip-meta-and-name rst)]
              (recur more
                     (into imports (clj-ns-requires-from-tokens after))
                     (conj entries {:line line :text (str "ns " nm)})
                     tests))

            ("defn" "defn-" "defmacro")
            (let [;; Scan only header tokens, stopping right after `[params]` for single-arity
                  toks (let [inner-end (dec (count text))]
                         (loop [pos 1 acc [] seen-name? false]
                           (if (or (>= (count acc) 10) (>= pos inner-end))
                             acc
                             (if-let [[tok nxt] (next-sexpr-token text pos)]
                               (if (and (> nxt pos) (<= nxt inner-end))
                                 (let [acc' (conj acc tok)]
                                   (cond
                                     (and seen-name? (str/starts-with? tok "[")) acc'
                                     (and (pos? (count acc)) (not (str/starts-with? tok "^")) (not seen-name?))
                                     (recur nxt acc' true)
                                     :else (recur nxt acc' seen-name?)))
                                 acc)
                               acc))))
                  [priv? nm after] (clj-skip-meta-and-name (rest toks))
                  args (clj-arglists-from-tokens after)
                  nm-s (str (when priv? "^:private ") nm)]
              (recur more imports
                     (conj entries {:line line :text (clip-str (str head " " nm-s (when (seq args) (str " " args))) 130)})
                     tests))

            "defmulti"
            (let [[priv? nm _] (clj-skip-meta-and-name (rest (form-tokens text 4)))]
              (recur more imports
                     (conj entries {:line line :text (clip-str (str "defmulti " (when priv? "^:private ") nm) 120)})
                     tests))

            "defmethod"
            (let [rst (vec (rest (form-tokens text 6)))
                  nm (first rst)
                  dispatch (second rst)
                  args (clj-arglists-from-tokens (drop 2 rst))]
              (recur more imports
                     (conj entries {:line line :text (clip-str (str "defmethod " nm " " dispatch (when (seq args) (str " " args))) 130)})
                     tests))

            ("defprotocol" "defrecord" "deftype")
            (let [rst (vec (rest (form-tokens text 20)))
                  [_ nm after] (clj-skip-meta-and-name rst)
                  extra (if (= head "defprotocol")
                          (->> after
                               (filter #(str/starts-with? % "("))
                               (map #(let [ps (form-tokens % 3)] (str "(" (first ps) " " (collapse-ws (second ps)) ")")))
                               (str/join " "))
                          (when (and (seq after) (str/starts-with? (first after) "[")) (collapse-ws (first after))))]
              (recur more imports
                     (conj entries {:line line :text (clip-str (str head " " nm (when (seq extra) (str " " extra))) 130)})
                     tests))

            ("def" "defonce")
            (let [[priv? nm _] (clj-skip-meta-and-name (rest (form-tokens text 4)))]
              (recur more imports
                     (conj entries {:line line :text (clip-str (str head " " (when priv? "^:private ") nm) 110)})
                     tests))

            "deftest"
            (let [[_ nm _] (clj-skip-meta-and-name (rest (form-tokens text 4)))]
              (recur more imports
                     (cond-> entries all (conj {:line line :text (str "deftest " nm)}))
                     (conj tests {:line line :name (str nm)})))

            (recur more imports entries tests)))))))

;; ---------------------------------------------------------------------------
;; Fallback outlines for Scheme, Python, Swift, JS/TS, C, Markdown, Shell
;; ---------------------------------------------------------------------------

(def ^:private line-patterns
  {:scheme #"^\s*\((?:define-public|define-syntax-rule|define-syntax|define-record-type\*?|define-module|define)\s+[^\s)]+"
   :python #"^\s*(?:async\s+)?(?:def|class)\s+[A-Za-z_][A-Za-z0-9_]*[^:]*"
   :swift #"^\s*(?:(?:public|internal|private|fileprivate|open|final|static|override)\s+)*(?:func|struct|class|enum|protocol|actor|extension)\s+[^{]+"
   :js #"^\s*(?:export\s+(?:default\s+)?)?(?:async\s+)?(?:function|class|interface|type|const\s+\w+\s*=\s*(?:async\s+)?\()[^{;]*"
   :c #"^(?:(?:static|inline|extern)\s+)*[A-Za-z_][A-Za-z0-9_*\s]+\([^;]*\)\s*(?:\{|$)|^\s*(?:typedef\s+)?(?:struct|enum|union)\s+[A-Za-z_][A-Za-z0-9_]*"
   :markdown #"^#{1,4}\s+.+"
   :shell #"^\s*(?:function\s+)?[A-Za-z_][A-Za-z0-9_-]*\s*\(\)\s*\{?"})

(defn- outline-regex
  [lang text]
  (let [lines (split-lines-vec text)
        rx (get line-patterns lang)]
    {:lang lang
     :lines (count lines)
     :imports []
     :tests []
     :entries (if-not rx
                []
                (vec (keep-indexed
                      (fn [idx l]
                        (when-let [m (re-find rx l)]
                          {:line (inc idx) :text (clip-str (collapse-ws m) 120)}))
                      lines)))}))

;; ---------------------------------------------------------------------------
;; Public entrypoints
;; ---------------------------------------------------------------------------

(defn extract
  "Parse SOURCE string for PATH (used for extension detection) into structured
  outline data: {:lang :lines :imports :entries :tests}."
  ([path source] (extract path source {}))
  ([path source opts]
   (let [lang (detect-lang path)]
     (case lang
       :zig (outline-zig source opts)
       :malm (outline-malm source opts)
       :clojure (outline-clojure source opts)
       (outline-regex lang source)))))

(defn render
  "Format the outline of SOURCE for PATH into a compact, bounded string with
  1-based line numbers. OPTS: {:all bool :from line :max entries :chars max-chars}."
  ([path source] (render path source {}))
  ([path source opts]
   (let [{:keys [all from max chars] :or {all false from 1 max default-max-entries chars default-max-chars}} opts
         {:keys [lang lines imports entries tests]} (extract path source {:all all})]
     (if (zero? lines)
       (format "(%s — empty file)" path)
       (let [from (clojure.core/max 1 (long from))
             filtered (if (> from 1) (vec (filter #(>= (:line %) from) entries)) entries)
             width (clojure.core/max 1 (count (str lines)))
             header (format "(%s — %d lines, %s%s)" path lines (name lang) (if (> from 1) (str ", from line " from) ""))
             imp-line (when (and (= from 1) (seq imports))
                        (str "imports: " (clip-str (str/join ", " imports) 240)))
             test-line (when (and (not all) (seq tests))
                         (format "tests: %d (first at line %d; pass {:all true} to list)"
                                 (count tests) (:line (first tests))))
             prefix (cond-> [header]
                      imp-line (conj imp-line))
             prefix-chars (reduce + 0 (map #(inc (count %)) prefix))
             footer-reserve (if test-line (+ 90 (count test-line)) 90)
             budget (clojure.core/max 200 (- chars prefix-chars footer-reserve))
             fmt-entry (fn [{:keys [line text]}] (format (str "%" width "d: %s") line text))
             [shown rest-entries]
             (loop [[e & more :as es] filtered acc [] used 0]
               (if (or (empty? es) (>= (count acc) max))
                 [acc es]
                 (let [s (fmt-entry e)
                       nxt (+ used (count s) 1)]
                   (if (and (seq acc) (> nxt budget))
                     [acc es]
                     (recur more (conj acc s) nxt)))))
             omitted (count rest-entries)
             next-line (some-> (first rest-entries) :line)
             body (cond-> (into prefix (when (seq shown) (cons "" shown)))
                    (and (empty? shown) (or (> from 1) (and (empty? imports) (empty? tests))))
                    (conj "" "(no declarations found)")
                    (pos? omitted)
                    (conj (format "\n[%d more; next: (outline %s {:from %d})]" omitted (pr-str (str path)) next-line))
                    test-line
                    (conj (str (when (zero? omitted) "\n") test-line)))]
         (str/join "\n" body))))))
