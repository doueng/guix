#!/usr/bin/env snabb
;; lint step live-paths: over generated Zig and Clojure files, a file is flagged
;; exactly when it is code outside the allowlist with a /run/ or /sys/fs/bpf/
;; literal that is neither a Guix system path nor commented out, and each flag
;; names the planted line.
(require '[babashka.fs :as fs] '[clojure.string :as str]
         '[clojure.test :refer [deftest is run-tests]]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])
(load-file (str (fs/parent (fs/absolutize *file*)) "/live_paths.clj"))
(alias 'lp 'checks.live-paths)

(def seed (or (some-> (System/getenv "PBT_SEED") parse-long) (System/currentTimeMillis)))
(def trials (or (some-> (System/getenv "PBT_TRIALS") parse-long) 300))
(defn check [name p]
  (let [r (tc/quick-check trials p :seed seed)]
    (when-not (:pass? r) (println name "seed" seed (pr-str (:shrunk r))))
    (:pass? r)))

(def segment (gen/fmap #(str/join "/" %) (gen/vector (gen/not-empty gen/string-alpha-numeric) 0 3)))
(def live-lit
  (gen/one-of [(gen/let [root (gen/elements ["/run/" "/sys/fs/bpf/"])
                         rest (gen/such-that #(not (str/blank? %)) segment)]
                 (str root rest))
               ;; a sibling that only shares a system prefix's spelling is live
               (gen/let [p (gen/elements lp/system-prefixes) tail (gen/not-empty gen/string-alpha-numeric)]
                 (str p "-" tail))]))
(def safe-lit (gen/one-of [(gen/fmap #(str % "/") (gen/elements lp/system-prefixes))
                           (gen/elements lp/system-prefixes)
                           (gen/return "/run/")
                           (gen/fmap #(str "/tmp/" %) segment)
                           (gen/fmap #(str "run/" %) segment)]))

;; A line is code or a comment, in the comment syntax of the file's language.
(defn line-gen [lang]
  (gen/let [kind (gen/elements [:live :safe :plain])
            lit (case kind :live live-lit :safe safe-lit :plain (gen/return nil))
            comment? (gen/frequency [[5 (gen/return false)] [1 (gen/return true)]])]
    (let [zig? (= lang :zig)
          code (if lit
                 (if zig? (str "const p = \"" lit "\";") (str "(def p \"" lit "\")"))
                 (if zig? "const x = 1;" "(def x 1)"))]
      {:text (str (when comment? (if zig? "// " ";; ")) code)
       :live? (and (= kind :live) (not comment?))})))

;; :script files have no extension, so only their shebang says whether they are code.
(def file-gen
  (gen/let [lang (gen/elements [:zig :clj :script])
            shebang (gen/elements ["#!/usr/bin/env snabb" "#!/usr/bin/env bb" "#!/bin/sh" ""])
            where (gen/elements [:free :allowed-file :allowed-dir :non-code])
            name (gen/not-empty gen/string-alpha-numeric)
            lines (gen/vector (line-gen lang) 1 8)]
    (let [ext (case lang :zig ".zig" :clj ".clj" :script "")
          code? (or (not= lang :script) (boolean (re-find #"snabb|bb" shebang)))
          path (case where
                 :free (str "desktop/x/" name ext)
                 :allowed-file "desktop/lib/session.clj"
                 :allowed-dir (str "desktop/build/root-helper/src/" name ext)
                 :non-code (str "docs/" name ".html"))]
      {:path path :first-line (if (and (= lang :script) (not= where :non-code)) shebang "") :lines lines
       :flag? (and (= where :free) code? (some :live? lines))})))

(defn allow-target [k] (if (str/ends-with? k "/") (str k "x.zig") k))

(deftest flagged-exactly-when-free-code-spells-a-live-path-or-allow-goes-stale
  (is (check "live-paths"
             (prop/for-all [{:keys [path first-line lines flag?]} file-gen
                            dropped (gen/set (gen/elements (sort (keys lp/allow))) {:max-elements 3})]
               (let [text (str/join "\n" (map :text lines))
                     targets (into {} (for [k (keys lp/allow) :when (not (dropped k))] [(allow-target k) ["" (constantly "")]]))
                     files (assoc targets path [first-line (constantly text)])
                     ps (lp/problems files)
                     [flags stale] ((juxt remove filter) #(str/starts-with? % "checks.live-paths/allow") ps)
                     want (for [[i l] (map-indexed vector lines) :when (and flag? (:live? l))] (str path ":" (inc i) ":"))
                     covered? (fn [k] (if (str/ends-with? k "/") (str/starts-with? path k) (= path k)))
                     want-stale (sort (remove covered? dropped))]
                 (and (= (count want) (count flags))
                      (every? (fn [[w p]] (str/starts-with? p w)) (map vector want flags))
                      (= (count want-stale) (count stale))
                      (every? (fn [[k p]] (str/includes? p (str " " k ","))) (map vector want-stale stale))))))))

(println "live-paths PBT seed" seed)
(let [{:keys [fail error]} (run-tests)] (System/exit (if (pos? (+ fail error)) 1 0)))
