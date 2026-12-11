(ns keylog
  "The personal keybinding log: one tab-separated row per binding, never typed text.
  Rows are TIME PROGRAM KEYS EFFECT KIND 2. The file still holds older rows
  that read-log skips: schema 1 rows (four fields, before 2026-10-26) and rows
  of programs the desktop no longer runs (retired)."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(def version 2)

(def kinds #{"action" "leader" "cancel" "forward"})

(def ^:dynamic *silent*
  "True while a palette runs its choice, which it has already logged."
  false)

(defn path []
  (or (System/getenv "KEYLOG_FILE")
      (str (or (System/getenv "XDG_STATE_HOME") (str (fs/home) "/.local/state"))
           "/keybindings/keys.tsv")))

(def program-names [[#"^\.?emacs" "emacs"] [#"^nvim$" "neovim"]])

(defn program-id
  "The stable id for NAME, a program or process name, such as emacs or neovim."
  [name]
  (let [n (str/lower-case (str name))]
    (or (some (fn [[re id]] (when (re-find re n) id)) program-names)
        (-> n (str/replace #"[^a-z0-9-]+" "-") (str/replace #"^-+|-+$" "")))))

(defn line
  "The schema 2 row for KIND, PROGRAM, KEYS and EFFECT at TIME, with a newline."
  [time kind program keys effect]
  (when-not (kinds kind)
    (throw (ex-info (str "Unknown keylog kind: " kind) {:kind kind})))
  (let [clean #(str/replace (str %) #"[\t\n]" " ")]
    (str (str/join "\t" (map clean [time (program-id program) keys effect kind version])) "\n")))

(defn now []
  (.format (java.time.LocalDateTime/now)
           (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss")))

(defn log!
  "Append that PROGRAM handled KEYS as KIND with EFFECT."
  [kind program keys effect]
  (when-not *silent*
    (let [p (path)]
      (fs/create-dirs (fs/parent p))
      (spit p (line (now) kind program keys effect) :append true))))

(def retired
  "Programs the desktop no longer runs, whose rows (October and November 2026)
  the log keeps but nothing reads: Hyprland, replaced by segel (T341), and
  Herdr, replaced by Rex (T236)."
  #{"hyprland" "herdr"})

(defn parse-line
  "The row in LINE as a map, or nil when it is not a schema 2 row."
  [line]
  (let [fields (str/split line #"\t" -1)]
    (when (= 6 (count fields))
      (let [[time program keys effect kind v] fields]
        (when (and (= (str version) v) (kinds kind))
          {:time time :program program :keys keys :effect effect :kind kind :version version})))))

(defn old-line?
  "Whether LINE is one of the older rows read-log skips: schema 1 (four
  fields) or a row of a retired program."
  [line]
  (let [fields (str/split line #"\t" -1)]
    (or (= 4 (count fields))
        (boolean (some-> (parse-line line) :program retired)))))

(defn read-log
  "The rows of the log at PATH (default path): {:rows the current rows in
  order, :old how many older rows it skipped, :unreadable how many lines are
  neither}."
  ([] (read-log (path)))
  ([p]
   (let [lines (if (fs/exists? p) (fs/read-all-lines p) [])
         old (count (filter old-line? lines))
         rows (vec (remove (comp retired :program) (keep parse-line lines)))]
     {:rows rows :old old :unreadable (- (count lines) old (count rows))})))
