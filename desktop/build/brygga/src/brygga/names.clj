(ns brygga.names
  (:require [brygga.cells :as cells]
            [clojure.string :as str]))

(def shells #{"fish" "bash" "zsh" "sh" "dash" "nu" "ksh" "tcsh" "elvish" "xonsh" "skal"})

(defn- basename [p] (last (str/split (str p) #"/")))

(defn program [fg]
  (when fg
    (let [raw (some #(when-not (str/blank? %) %) [(some-> (:script fg) basename) (some-> (:argv0 fg) basename) (:name fg)])
          n (-> (str raw)
                (str/replace #"^-+" "")
                (str/replace #"^\." "")
                (str/replace #"-(real|wrapped)$" "")
                (str/replace #"-[0-9][0-9.]*$" "")
                (str/replace #"\.(js|mjs|cjs|py|rb|pl|bb|clj)$" ""))]
      (cond (str/blank? n) nil
            (= n "emacsclient") "emacs"
            :else n))))

(def interpreters
  #{"node" "bun" "deno" "python" "python3" "ruby" "perl" "bb" "java" "ld-linux-aarch64.so.1"})

(defn- typed-command [info]
  (when (shells (some-> (:name (:title-owner info)) (str/replace #"^-" "")))
    (let [w (first (str/split (str/trim (str (:title info))) #"\s+"))]
      (when-not (or (str/blank? w) (str/starts-with? w "~") (str/starts-with? w "/") (str/includes? w "…"))
        (basename w)))))

(defn- shown-program [info]
  (let [prog (program (:fg info))]
    (if (and (interpreters prog) (nil? (:script (:fg info))))
      (or (not-empty (:app info)) (typed-command info) prog)
      prog)))

(defn path-of [pwd]
  (when-not (str/blank? pwd)
    (if-let [[_ p] (re-matches #"file://[^/]*(/.*)" pwd)]
      (try (java.net.URLDecoder/decode (str/replace p "+" "%2B") "UTF-8") (catch Exception _ p))
      pwd)))

(defn cwd [info]
  (let [fg (:fg info)]
    (or (when (and (:pwd info) (or (nil? (:pwd-owner info)) (= (:pid (:pwd-owner info)) (:pid fg))))
          (path-of (:pwd info)))
        (:cwd fg)
        (path-of (:pwd info)))))

(defn tilde [path home]
  (cond (str/blank? path) nil
        (and (seq home) (= path home)) "~"
        (and (seq home) (str/starts-with? path (str home "/"))) (str "~" (subs path (count home)))
        :else path))

(defn dir-name [path home]
  (let [t (tilde path home)]
    (cond (nil? t) nil
          (#{"~" "/"} t) t
          :else (basename (str/replace t #"/+$" "")))))

(defn short-dir [path home]
  (when-let [t (tilde path home)]
    (let [parts (str/split t #"/")]
      (if (> (count parts) 3) (str "…/" (str/join "/" (take-last 2 parts))) t))))

(defn ssh-host [title]
  (when-not (str/blank? title)
    (or (second (re-find #"@([A-Za-z0-9._-]+)" title))
        (when (re-matches #"[A-Za-z0-9._-]+" title) title))))

(defn- fit [s n] (cells/fit s n))

(def max-name 16)

(def own-window {"rex-chrome" "Chrome"})

(defn pane-name [info home]
  (let [prog (shown-program info)
        n (cond (nil? prog) (dir-name (cwd info) home)
                (own-window prog) (or (not-empty (str/trim (str (:title info)))) (own-window prog))
                (shells prog) (or (dir-name (cwd info) home) prog)
                (= "ssh" prog) (or (ssh-host (:title info)) "ssh")
                :else prog)]
    (some-> n (fit max-name))))

(defn pane-title [info home]
  (let [prog (shown-program info)
        dir (short-dir (cwd info) home)]
    (cond (= "ssh" prog) (str "ssh " (or (ssh-host (:title info)) ""))
          (own-window prog) (let [t (str/trim (str (:title info)))]
                              (if (str/blank? t) (own-window prog) (str (own-window prog) ": " t)))
          (and prog dir) (str prog " " dir)
          :else (or prog dir))))

(defn rex-default-label? [label]
  (boolean (re-matches #"Window [0-9a-f]{8}" (str label))))

(defn manual-label? [label startup]
  (not (or (str/blank? label) (rex-default-label? label) (some #(= label (:label %)) startup))))

(defn- runs-its-command?
  "Whether prog is the startup command's own program, or an interpreter that may run it (pi runs as bb)."
  [spec prog]
  (when-let [cmd (first (:command spec))]
    (or (= prog (program {:argv0 cmd})) (interpreters prog))))

(defn tab-name [win info home startup]
  (let [l (:label win)
        spec (some #(when (= l (:label %)) %) startup)
        prog (program (:fg info))]
    (cond (manual-label? l startup) l
          (runs-its-command? spec prog) l
          :else (or (when info (pane-name info home)) (when spec l)))))

(defn session-name [id label sessions]
  (if-not (str/blank? label)
    label
    (if-let [i (first (keep-indexed #(when (= id (first %2)) %1) sessions))]
      (str "session " (inc i))
      "session")))
