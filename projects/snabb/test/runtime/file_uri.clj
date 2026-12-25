(require '[babashka.fs :as fs] '[clojure.java.io :as io] '[clojure.string :as str]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen] '[clojure.test.check.properties :as prop])
(import '(java.io File) '(java.net URI) '(java.nio.file Paths))

(def pieces
  "What a name is made of, by kind. A case draws from some kinds only."
  {:plain ["a" "Z" "0" "-" "_" "~" "x.y"]
   :blank [" " "\t" "\n" "\u007f"]
   :percent ["%" "%%"]
   :escape-like ["%41" "%2F" "%c3%a5" "%zz"]
   :legal ["!" "$" "&" "'" "(" ")" "*" "+" "," ";" "=" ":" "@"]
   :reserved ["#" "?" "[" "]"]
   :unwise ["\"" "<" ">" "\\" "^" "`" "{" "|" "}"]
   :wide ["å" "ß" "☃" "é"]
   :astral ["😀" "𝄞"]})

(def gen-case
  (gen/let [kinds (gen/not-empty (gen/set (gen/elements (vec (keys pieces)))))
            parts (gen/not-empty (gen/vector (gen/bind (gen/elements (vec kinds))
                                                       (fn [k] (gen/fmap #(vector k %) (gen/elements (pieces k))))) 1 20))
            dir? gen/boolean]
    {:kinds (set (map first parts)) :name (str/join (map second parts)) :dir? dir?}))

(def path-chars
  "RFC 3986's pchar without the escapes, and the slash."
  (set (map int "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-._~!$&'()*+,;=:@/")))

(defn escaped [path]
  (str/join (for [b (.getBytes ^String path "UTF-8") :let [b (bit-and b 0xff)]]
              (if (path-chars b) (char b) (format "%%%02X" b)))))

(def reached (atom #{}))

(defn holds? [root {:keys [kinds name dir?]}]
  (let [f (io/file root name) path (str f)]
    (swap! reached into (conj kinds (if dir? :dir :file)))
    (if dir? (fs/create-dirs f) (spit f name))
    (try
      (let [uri (.toUri (.toPath f)) file-uri (.toURI f) end (if dir? "/" "")]
        (and (= (str "file://" (escaped path) end) (str uri))
             (= (str path end) (.getPath uri) (.getPath file-uri))
             (= (str "file:" (escaped path) end)
                (str/replace (str file-uri) #"[^\x00-\x7f]+" escaped))
             (every? #(= path (str %))
                     [(Paths/get uri) (Paths/get file-uri) (File. uri) (File. file-uri)
                      (io/file uri) (io/file (.toURL uri)) (Paths/get (URI. (str uri)))])
             (or dir?
                 (every? #(= name (slurp %)) [uri file-uri (.toURL uri) (str uri) (io/reader uri) (io/input-stream (str uri))]))
             (or dir?
                 (every? (fn [to] (spit f "") (spit to name) (= name (slurp f))) [uri (.toURL uri) (str uri)]))))
      (finally (fs/delete-tree f)))))

(let [root (str (fs/create-temp-dir {:prefix "file-uri"}))
      n (* 300 (parse-long (or (System/getenv "PROPS_SCALE") "1")))
      seed (some-> (System/getenv "PROPS_SEED") parse-long)
      r (try (tc/quick-check n (prop/for-all [c gen-case] (holds? root c)) :seed seed)
             (finally (fs/delete-tree root)))
      missed (remove @reached (concat (keys pieces) [:file :dir]))
      ok? (and (:pass? r) (empty? missed))]
  (println (if ok? "ok  " "FAIL") "a file URI escapes its path as RFC 3986 asks, and leads back to the file"
           (if ok? "" (pr-str {:seed (:seed r) :missed missed :smallest (get-in r [:shrunk :smallest]) :result (:result r)})))
  (System/exit (if ok? 0 1)))
