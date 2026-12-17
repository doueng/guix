;; The pipeline: text -> nodes -> expanded nodes -> typed tree -> Zig.
(ns malm.core
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [malm.read :as r]
            [malm.expand :as x]
            [malm.check :as c]
            [malm.emit :as e]
            [malm.interp :as i]))

(defn load-imported-module
  "Resolves rel-path relative to dir, parses/expands/checks it as a module
  sharing the caller's counter atom so internal Zig ids stay unique in interp/smt."
  [dir rel-path counter]
  (let [p (str (fs/normalize (fs/path dir rel-path)))
        _ (when (contains? c/*loading-paths* p)
            (throw (ex-info (str "cyclic module import: " p) {:malm/error :E222 :span [0 0]})))
        s (try (slurp p)
               (catch Exception _
                 (throw (ex-info (str "cannot read imported module " p) {:malm/error :E301 :span [0 0]}))))
        parent (str (or (fs/parent p) "."))]
    (binding [c/*source-dir* parent
              c/*load-module* load-imported-module
              c/*loading-paths* (conj c/*loading-paths* p)]
      (try (-> s r/read-all x/expand-all (c/check-program {:require-main? false :module? true :counter counter}))
           ;; an error inside the module points into the module, not at its importer
           (catch clojure.lang.ExceptionInfo x
             (let [d (ex-data x)]
               (throw (if (and (:malm/error d) (not (:malm/file d)))
                        (ex-info (ex-message x) (assoc d :malm/file p :malm/source s) x)
                        x))))))))

(defn checked
  "The typed program for source text s; throws ex-info with :malm/error."
  ([s] (checked s "."))
  ([s dir]
   (binding [c/*source-dir* (or dir ".")
             c/*load-module* load-imported-module]
     (-> s r/read-all x/expand-all c/check-program))))

(defn zig
  ([s] (zig s "."))
  ([s dir] (e/emit-program (checked s dir))))

(defn checked-module
  "The typed module for source text s: no main, public struct names."
  ([s] (checked-module s "."))
  ([s dir]
   (binding [c/*source-dir* (or dir ".")
             c/*load-module* load-imported-module]
     (-> s r/read-all x/expand-all (c/check-program {:require-main? false :module? true})))))

(defn checked-library
  "The typed program for source text s, main or not: what malm verify and
  malm pbt check, so they take a module such as segel's clip.malm."
  ([s] (checked-library s "."))
  ([s dir]
   (binding [c/*source-dir* (or dir ".")
             c/*load-module* load-imported-module]
     (-> s r/read-all x/expand-all (c/check-program {:require-main? false})))))

(defn zig-module
  "Zig module source for s; opts {:rt path} imports the shared runtime."
  ([s source] (zig-module s source "."))
  ([s source dir] (zig-module s source dir nil))
  ([s source dir opts] (e/emit-module (checked-module s dir) source opts)))

(defn interpret
  ([s] (interpret s "."))
  ([s dir] (i/run (checked s dir))))

(defn errors
  "The compile errors of ex (source s at file) as data, in source order:
  one per broken defn when check got that far, else the one."
  [file s ex]
  (let [d (ex-data ex)
        file (:malm/file d file)
        s (:malm/source d s)]
    (vec (for [e (or (:malm/errors d) [(assoc d :message (ex-message ex))])
               :let [{:keys [malm/error span from]} e
                     [l col] (r/line-col s (first span))]]
           (cond-> {:code error :message (:message e) :file file :line l :col col :span span}
             (:fn e) (assoc :fn (:fn e))
             from (assoc :from (let [[ml mc] (r/line-col s (first (:span from)))]
                                 {:macro (:macro from) :line ml :col mc})))))))

(defn explain
  "One line per compile error of source s at file."
  [file s ex]
  (str/join "\n" (for [{:keys [code message file line col from]} (errors file s ex)]
                    (str file ":" line ":" col ": error " (name code) ": " message
                         (when from
                           (str " (in the expansion of macro " (:macro from) " defined at " file ":" (:line from) ":" (:col from) ")"))))))

(defn expanded
  "The macro-expanded top-level forms of s, as data (tags and flags in
  metadata)."
  [s]
  (mapv x/node->data (-> s r/read-all x/expand-all)))

(defn source-str
  "Malm source text for form d from expanded: tags as ^T, flags as ^:f."
  [d]
  (let [{:keys [tag malm/flags]} (meta d)
        pre (str (apply str (for [f flags] (str "^:" (name f) " ")))
                 (when tag (str "^" tag " ")))
        body (cond (seq? d) (str "(" (str/join " " (map source-str d)) ")")
                   (vector? d) (str "[" (str/join " " (map source-str d)) "]")
                   (map? d) (str "{" (str/join " " (map (fn [[k v]] (str (source-str k) " " (source-str v))) d)) "}")
                   (integer? d) (str d)
                   (string? d) (r/escape-str d)
                   :else (pr-str d))]
    (str pre body)))
