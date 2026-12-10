#!/usr/bin/env snabb
;; resolve.bb [FILE...]: analyse every snabb script without running it, so a
;; symbol nothing defines fails make lint (lint.bb step resolve). T404's bb ->
;; snabb rewrite renamed (def bb ...) to (def snabb ...) but left the uses, and
;; make switch died with Unable to resolve symbol: bb (T413).
;;
;; Each script is checked in its own snabb process: forms that set up names
;; (ns, require, defmacro, defrecord, ...) and defs of paths built from *file*
;; are evaluated, as are add-classpath calls with such paths; every other top-level form is analysed as the body of a fn
;; that never runs, which resolves its symbols. A script's classpath is the
;; :paths of the nearest bb.edn, else desktop/lib, plus what the script adds.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.edn :as edn]
         '[clojure.java.io :as io] '[clojure.string :as str] '[clojure.walk :as walk])

(def root (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." ".."))))

(def direct
  '#{ns require use import refer alias in-ns refer-clojure defmacro defrecord deftype defprotocol
     definterface extend-protocol extend-type extend defmulti defmethod declare comment})

(def pure
  "Symbols a def may use and still be evaluated: path arithmetic over *file*."
  '#{str fs/path fs/parent fs/real-path fs/normalize fs/absolutize fs/file fs/canonicalize fs/home
     io/file *file* System/getProperty System/getenv or some-> -> ->> babashka.fs/parent babashka.fs/path})

(defn pure? [x defined]
  (every? #(or (pure %) (defined %)) (filter symbol? (tree-seq coll? seq x))))

(defn pure-def? [form defined]
  (and (seq? form) (= 'def (first form)) (= 3 (count form)) (pure? (nth form 2) defined)))

(defn check-one [path]
  (binding [*file* (str (fs/absolutize path))]
    (with-open [r (java.io.PushbackReader. (io/reader path))]
      (loop [defined #{}]
        (let [form (read {:eof ::eof :read-cond :allow :features #{:bb :clj}} r)]
          (when-not (= form ::eof)
            (let [head (when (seq? form) (first form))
                  hname (when (symbol? head) (symbol (name head)))
                  pdef? (pure-def? form defined)]
              (try
                (cond (contains? direct hname) (eval form)
                      pdef? (eval form)
                      (= 'load-file hname) (eval form)
                      (= 'add-classpath hname) (when (pure? (rest form) defined) (eval form))
                      :else (eval (list 'fn [] form)))
                (catch Throwable e
                  (println (str path ": " (ex-message e)
                                (when-let [head (when (seq? form) (take 2 form))] (str " in " (pr-str head)))))
                  (System/exit 1)))
              (recur (cond-> defined pdef? (conj (second form)))))))))))

(defn first-line [f]
  (with-open [r (io/reader (str root "/" f))] (or (.readLine r) "")))

(defn tracked []
  (str/split-lines (:out (p/sh {:dir root} "jj" "file" "list"))))

(def skip
  "Scripts this check cannot analyse, with why."
  {"desktop/build/zig-radical/demo.bb" "needs snabb.pty, newer than Home's snabb 0.5.0 until make home builds it"})

(defn allowed-elsewhere
  "Globs .snabb-only keeps on other runtimes (a line with no RULE)."
  []
  (for [l (str/split-lines (slurp (str root "/.snabb-only")))
        :let [[glob & rules] (str/split (str/trim (first (str/split l #"#" 2))) #"\s+")]
        :when (and (seq glob) (empty? rules))]
    glob))

(defn scripts []
  (let [globs (allowed-elsewhere)]
    (->> (tracked)
         (filter #(fs/regular-file? (str root "/" %)))
         (filter #(or (str/ends-with? % ".bb") (re-find #"^#!.*\bsnabb\b" (first-line %))))
         (remove #(some (fn [g] (.matches (.getPathMatcher (java.nio.file.FileSystems/getDefault) (str "glob:" g))
                                          (fs/path %)))
                        globs))
         (remove skip))))

(defn classpath [f]
  (let [dir (fs/parent (fs/absolutize (fs/path root f)))
        edn-file (loop [d dir] (cond (nil? d) nil
                                     (fs/exists? (fs/path d "bb.edn")) (fs/path d "bb.edn")
                                     (= (str d) root) nil
                                     :else (recur (fs/parent d))))
        paths (when edn-file (:paths (edn/read-string (slurp (str edn-file)))))]
    (str/join ":" (if (seq paths)
                      (map #(str (fs/normalize (fs/path (fs/parent edn-file) %))) paths)
                      [(str root "/desktop/lib")]))))

(defn check [f]
  (let [{:keys [exit out err]} (p/sh {:dir root :continue true} "timeout" "60" "snabb" "-cp" (classpath f)
                                     (str *file*) "--one" f)]
    (when-not (zero? exit)
      (str/trim (if (str/blank? out) (str f ": " (or (re-find #"Message:.*" err) err)) out)))))

(cond
  (= "--one" (first *command-line-args*)) (check-one (second *command-line-args*))
  (= *file* (System/getProperty "babashka.file"))
  (let [problems (remove nil? (pmap check (or (seq *command-line-args*) (scripts))))]
    (run! println problems)
    (System/exit (if (seq problems) 1 0))))
