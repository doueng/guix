(ns bbh.super.emacs
  "The super-agent's surfaces live in one terminal Emacs daemon, `bbh-super`:
  a buffer per Worker, the Router and the Inbox. The controller reaches it with
  emacsclient. There is no other place to put them, so a daemon that is not
  running is an error that says how to start it."
  (:require [babashka.classpath :as classpath]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(def ^:private lib-dir
  "desktop/lib, where resume.clj lives, loaded only by attach!, so that bbh
  run with -cp src, as its tests do, needs nothing outside it."
  (some-> *file* fs/real-path (fs/path "../../../../../../lib") fs/normalize str))

(defn server
  "The Emacs server name the super-agent's daemon runs under: bbh-super, or
  BBH_EMACS_SERVER, which the test runner points at a daemon that does not
  exist so no test reaches yours. Read from the process environment, which
  the test fixture's hermetic getenv does not cover."
  []
  (or (System/getenv "BBH_EMACS_SERVER") "bbh-super"))

(def ^:dynamic *emacsclient* "emacsclient")

(def timeout-seconds
  "How long a call waits for the daemon. A daemon that does not answer, such
  as one stuck on a prompt, is then an error rather than a stuck controller."
  30)

(defn- elisp-string [s]
  (str "\"" (-> (str s) (str/replace "\\" "\\\\") (str/replace "\"" "\\\"")) "\""))

(declare elisp)

(defn- elisp-list [xs]
  (str "(" (str/join " " (map #(if (sequential? %) (elisp-list %) (elisp %)) xs)) ")"))

(defn elisp
  "Clojure data as an elisp form: strings, keywords as :keywords, symbols,
  numbers, nil, sequential collections as quoted lists, maps as quoted alists
  of strings. Quoted, so a list passed to a function is data, not a call."
  [x]
  (cond (nil? x) "nil"
        (true? x) "t"
        (string? x) (elisp-string x)
        (keyword? x) (str ":" (name x))
        (symbol? x) (str x)
        (number? x) (str x)
        (map? x) (str "'(" (str/join " " (for [[k v] x] (str "(" (elisp-string (name k)) " . " (elisp-string v) ")"))) ")")
        (sequential? x) (str "'" (elisp-list x))
        :else (throw (ex-info (str "No elisp for " (pr-str x)) {}))))

(defn call!
  "Call elisp function F with ARGS in the daemon and return what it printed.
  Throws {:error :emacs} with emacsclient's message when the daemon is not
  running or the call signals."
  [f & args]
  (let [form (str "(" f (when (seq args) " ") (str/join " " (map elisp args)) ")")
        {:keys [exit out err]} (p/shell {:out :string :err :string :continue true}
                                        *emacsclient* "-s" (server) (str "--timeout=" timeout-seconds) "--eval" form)]
    (when-not (zero? exit)
      (throw (ex-info (str "Emacs daemon " (server) ": " (str/trim (str err out))
                           (when (re-find #"(?i)socket|server" (str err))
                             (str ". Start it with `herd start bbh-emacs`, or by hand with `~/.local/bin/emacs --daemon=" (server) "`.")))
                      {:error :emacs :form form})))
    (str/trim out)))

(defn alive?
  "Whether the daemon answers within a few seconds."
  []
  (try (zero? (:exit (p/shell {:out :string :err :string :continue true}
                              *emacsclient* "-s" (server) "--timeout=5" "--eval" "t")))
       (catch Exception _ false)))

(defn read-string*
  "An elisp string printed by emacsclient, unquoted."
  [s]
  (if (and (str/starts-with? s "\"") (str/ends-with? s "\""))
    (-> (subs s 1 (dec (count s))) (str/replace "\\\"" "\"") (str/replace "\\\\" "\\"))
    s))

(defn open!
  "Open the bbh session of conversation CONVERSATION in the daemon, in DIR,
  as buffer TITLE, with ENV (a map of environment variables) added to its
  process. A live session of that conversation is kept. Returns the buffer
  name."
  [{:keys [conversation dir title env]}]
  (read-string* (call! "eng/bbh-super-open" conversation dir title env)))

(defn attach!
  "Replace this process with a terminal Emacs frame on the daemon running FORM.
  RESUME, a command such as [\"bbh\" \"inbox\"], is what Rex runs to bring the
  frame back after a restart (OSC 7577, desktop/lib/resume.clj); emacsclient
  then runs under its program's name, which Rex matches the pane against."
  ([form] (attach! form nil))
  ([form resume]
   (when lib-dir (classpath/add-classpath lib-dir))
   ((requiring-resolve 'resume/exec!)
    (cond-> {:argv [*emacsclient* "-s" (server) "-t" "--eval" form]}
      resume (assoc :report {:argv resume} :arg0 (first resume))))))
