;; The pipeline: text -> nodes -> expanded nodes -> typed tree -> Zig.
(ns malm.core
  (:require [babashka.fs :as fs]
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
      (-> s r/read-all x/expand-all (c/check-program {:require-main? false :module? true :counter counter})))))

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
  ([s source] (zig-module s source "."))
  ([s source dir] (e/emit-module (checked-module s dir) source)))

(defn interpret
  ([s] (interpret s "."))
  ([s dir] (i/run (checked s dir))))

(defn explain
  "A one-line message for a compile error of source s at file."
  [file s ex]
  (let [{:keys [malm/error span from]} (ex-data ex)
        [l col] (r/line-col s (first span))]
    (str file ":" l ":" col ": error " (name error) ": " (ex-message ex)
         (when from
           (let [[ml mc] (r/line-col s (first (:span from)))]
             (str " (in the expansion of macro " (:macro from) " defined at " file ":" ml ":" mc ")"))))))
