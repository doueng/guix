(ns keylog
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(def version 2)

(def kinds #{"action" "leader" "cancel" "forward"})

(def ^:dynamic *silent* false)

(defn path []
  (or (System/getenv "KEYLOG_FILE")
      (str (or (System/getenv "XDG_STATE_HOME") (str (fs/home) "/.local/state"))
           "/keybindings/keys.tsv")))

(def program-names [[#"^\.?emacs" "emacs"] [#"^nvim$" "neovim"]])

(defn program-id [name]
  (let [n (str/lower-case (str name))]
    (or (some (fn [[re id]] (when (re-find re n) id)) program-names)
        (-> n (str/replace #"[^a-z0-9-]+" "-") (str/replace #"^-+|-+$" "")))))

(defn line [time kind program keys effect]
  (when-not (kinds kind)
    (throw (ex-info (str "Unknown keylog kind: " kind) {:kind kind})))
  (let [clean #(str/replace (str %) #"[\t\n]" " ")]
    (str (str/join "\t" (map clean [time (program-id program) keys effect kind version])) "\n")))

(defn now []
  (.format (java.time.LocalDateTime/now)
           (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ss")))

(defn log! [kind program keys effect]
  (when-not *silent*
    (let [p (path)]
      (fs/create-dirs (fs/parent p))
      (spit p (line (now) kind program keys effect) :append true))))

(def retired #{"hyprland" "herdr"})

(defn parse-line [line]
  (let [fields (str/split line #"\t" -1)]
    (when (= 6 (count fields))
      (let [[time program keys effect kind v] fields]
        (when (and (= (str version) v) (kinds kind))
          {:time time :program program :keys keys :effect effect :kind kind :version version})))))

(defn old-line? [line]
  (let [fields (str/split line #"\t" -1)]
    (or (= 4 (count fields))
        (boolean (some-> (parse-line line) :program retired)))))

(defn read-log
  ([] (read-log (path)))
  ([p]
   (let [lines (if (fs/exists? p) (fs/read-all-lines p) [])
         old (count (filter old-line? lines))
         rows (vec (remove (comp retired :program) (keep parse-line lines)))]
     {:rows rows :old old :unreadable (- (count lines) old (count rows))})))
