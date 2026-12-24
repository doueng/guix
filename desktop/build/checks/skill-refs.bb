#!/usr/bin/env snabb
;; Fails when a skill names a path, make target or snabb task that does not
;; exist. Skills are read by agents that act on them, so a stale reference
;; sends them to a file that moved or a command that is gone.
;;
;;   snabb desktop/build/checks/skill-refs.bb [SKILL-DIR-OR-ROOT ...]
;;
;; Checked: absolute and ~/ paths anywhere in a skill's Markdown, and
;; `make TARGET` / `snabb TASK-OR-FILE` inside code (backticks or fences).
;; A placeholder is exempt: a token holding <...>, {...}, * or $, or an
;; all-caps word such as NAME, DATE or SUITE. A skill folder with an
;; UPSTREAM.md is a verbatim copy of another project and is skipped.
(require '[babashka.fs :as fs] '[clojure.edn :as edn] '[clojure.string :as str])

;; A backtick opens a path only when it is not closing a span, as in `a`/b.
(def path-re #"(?:^|[\s(\"'=\[]|(?<![^\s(])`)((?:~/|/)[A-Za-z0-9_.~/<>{}*$@:+,-]*[A-Za-z0-9_/>}*])")
(def cmd-re #"(?:^|[\s(;&|])(make|snabb)\s+([A-Za-z0-9_./:<>{}$-]+)")

(defn placeholder? [t]
  (boolean (or (re-find #"[<>{}*$]" t)
               (re-find #"(?<![A-Za-z])[A-Z][A-Z0-9_]{2,}(?![a-z.])" t))))

(defn code-lines
  "Pairs [line-number whole-line code-part], where code-part is the line in a
  fence or the line's backtick spans, kept apart so a command never spans two."
  [text]
  (loop [[l & more :as ls] (str/split-lines text) n 1 fence? false out []]
    (if (empty? ls)
      out
      (let [toggle? (str/starts-with? (str/triml l) "```")
            code (cond toggle? "" fence? l
                       :else (str/join "\u0000\n" (map second (re-seq #"`([^`]+)`" l))))]
        (recur more (inc n) (if toggle? (not fence?) fence?) (conj out [n l code]))))))

(defn problems
  "Missing references in text. ctx holds :exists? (path -> bool), :make
  (set of targets) and :snabb? (task-or-file -> bool)."
  [text {:keys [exists? make snabb?]}]
  (vec
   (concat
    (for [[n l _] (code-lines text)
          t (distinct (map second (re-seq path-re l)))
          :when (and (re-find #"[A-Za-z0-9]" t) (not (placeholder? t)) (not (exists? t)))]
      {:line n :ref t :kind :path})
    (for [[n _ code] (code-lines text)
          [_ tool arg] (re-seq cmd-re code)
          :when (and (not (str/starts-with? arg "-")) (not (placeholder? arg))
                     (not (if (= tool "make") (contains? make arg) (snabb? arg))))]
      {:line n :ref (str tool " " arg) :kind (keyword tool)}))))

(def home (System/getProperty "user.home"))
(defn expand [t] (if (str/starts-with? t "~/") (str home (subs t 1)) t))

(defn make-targets [makefile]
  (set (map second (re-seq #"(?m)^([A-Za-z0-9_.-]+):" (slurp makefile)))))

(defn bb-tasks [dir]
  (let [f (fs/file dir "bb.edn")]
    (if (fs/exists? f) (set (map str (keys (:tasks (edn/read-string (slurp f)))))) #{})))

(defn skill-files [root]
  (->> (fs/glob root "**.md")
       (map str)
       (remove #(some (fn [d] (fs/exists? (fs/file d "UPSTREAM.md")))
                      (take-while some? (iterate fs/parent (fs/parent %)))))
       sort))

(defn ctx-for [repo varv file]
  (let [dirs (->> [repo varv (fs/parent file) (fs/file (fs/parent file) "scripts")]
                  (concat (fs/glob repo "desktop/build/*"))
                  (map str) (filter fs/directory?))
        tasks (into #{} (mapcat bb-tasks) dirs)]
    {:exists? #(fs/exists? (expand %))
     :make (make-targets (fs/file repo "Makefile"))
     :snabb? #(if (str/ends-with? % ".bb")
                (boolean (some (fn [d] (fs/exists? (fs/file d %))) dirs))
                (contains? tasks %))}))

(def default-roots
  ["desktop/pi/agent/skills" ".agents/skills" "desktop/configs/antigravity/skills"])

(when (= *file* (System/getProperty "babashka.file"))
  (let [repo (str (fs/canonicalize (fs/path (fs/parent *file*) "../../..")))
        varv (or (System/getenv "VARV_CHECKOUT") (str home "/projects/varv"))
        roots (or (seq *command-line-args*) (map #(str repo "/" %) default-roots))
        files (mapcat skill-files roots)
        found (for [f files p (problems (slurp f) (ctx-for repo varv f))] (assoc p :file f))]
    (doseq [{:keys [file line ref kind]} found]
      (println (str (let [a (str (fs/absolutize file))] (if (str/starts-with? a (str repo "/")) (subs a (inc (count repo))) a)) ":" line ": " (name kind) " not found: " ref)))
    (if (seq found)
      (do (println (str "skill-refs: " (count found) " missing in " (count files)
                        " files (write a placeholder as NAME, DATE or <...>)"))
          (System/exit 1))
      (println (str "skill-refs: ok (" (count files) " files)")))))
