(ns skal.state)

(defonce env (atom (into (sorted-map) (System/getenv))))
(defonce cwd (atom (System/getProperty "user.dir")))
(defonce last-exit (atom 0))
(defonce jobs (atom (sorted-map)))
(defonce aliases (atom {}))
(defonce commands
  (atom {"ls" 'skal.builtins/ls "ps" 'skal.builtins/ps "df" 'skal.builtins/df
         "find" 'skal.builtins/find-files "open" 'skal.builtins/open
         "http-get" 'skal.builtins/http-get "from" 'skal.value/from "to" 'skal.value/to
         "parse" 'skal.parsers/parse "env" 'skal.builtins/env-table
         "sys" 'skal.builtins/sys "du" 'skal.builtins/du "http" 'skal.builtins/http
         "git-status" 'skal.builtins/git-status "jj-status" 'skal.builtins/jj-status
         "jj-log" 'skal.builtins/jj-log "services" 'skal.builtins/services
         "which" 'skal.builtins/which "hash" 'skal.programs/hash-table
         "explore" 'skal.explore/explore
         "pbcopy" 'skal.clipboard/pbcopy "pbpaste" 'skal.clipboard/pbpaste
         "describe" 'skal.help/describe "help" 'skal.help/help}))
(defonce tty (atom nil))
(defonce shell-pgid (atom nil))
(defonce interrupt-hook (atom nil))
(defonce current-pgids (atom #{}))
(defonce current-threads (atom #{}))
(defonce prompt-fn (atom nil))
(def default-prompt-symbol "λ")
(defonce prompt-symbol (atom default-prompt-symbol))
(defonce balanced-parens? (atom true))
(defonce prompt-highlight? (atom false))
(defonce dirs (atom {:back [] :fwd []}))
(defonce keymap (atom nil))

(defn home [] (or (get @env "HOME") (System/getProperty "user.home")))

(defn xdg-dir
  "The skal folder under the XDG base var (default under home), as a string.
  cljsh is skal's old name: when only the old cljsh folder exists, a
  data folder (migrate? true) moves to the new name and leaves a cljsh link
  behind; any other folder is read where it is."
  [var default migrate?]
  (let [base (or (not-empty (get @env var)) (str (home) "/" default))
        new (java.io.File. (str base "/skal"))
        old (java.io.File. (str base "/cljsh"))
        old-real? (and (.isDirectory old)
                       (not (java.nio.file.Files/isSymbolicLink (.toPath old))))]
    (cond (.exists new) (str new)
          (and old-real? migrate?)
          (try (java.nio.file.Files/move (.toPath old) (.toPath new) (make-array java.nio.file.CopyOption 0))
               (java.nio.file.Files/createSymbolicLink (.toPath old) (.toPath (java.io.File. "skal"))
                                                       (make-array java.nio.file.attribute.FileAttribute 0))
               (str new)
               (catch Exception _ (if (.exists new) (str new) (str old))))
          (.exists old) (str old)
          :else (str new))))

(defn history-file
  []
  (str (xdg-dir "XDG_DATA_HOME" ".local/share" true) "/history"))

(defn resolve-path
  [p]
  (let [p (str p)
        p (cond (= p "~") (home)
                (clojure.string/starts-with? p "~/") (str (home) (subs p 1))
                :else p)
        f (java.io.File. p)]
    (str (.normalize (.toPath (if (.isAbsolute f) f (java.io.File. ^String @cwd p)))))))

(defn env-vector
  "The child's environment as K=V strings: env with extra merged in; a nil
  value in extra leaves that variable out."
  [extra]
  (into [] (keep (fn [[k v]] (when (some? v) (str k "=" v)))) (merge @env extra)))
