(ns skal.exec-replace-property-test
  "exec PROGRAM is what sh's exec is: the same arguments, environment, folder,
  streams, signals and exit code reach the program, in the shell's own
  process, and nothing after it runs. sh, given the same script, is the oracle."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [skal.pbt :as pbt]))

(def ^:private root (str (fs/absolutize ".")))

(def ^:private probe
  (str "echo pid=$$; echo cwd=$PWD; echo A=$A B=$B; for a; do echo \"[$a]\"; done; "
       "grep -E 'SigIgn|SigBlk' /proc/self/status; "
       "for f in /proc/$$/fd/*; do case ${f##*/} in 0|1|2) ;; *) test -e $f && echo leaked=${f##*/};; esac; done; "
       "cat; echo to-stderr >&2; exit "))

(def ^:private gen-arg
  (gen/fmap str/join
            (gen/vector (gen/frequency [[4 gen/char-alphanumeric]
                                        [3 (gen/elements [" " "$A" "\"" "\\" "*" "|" ">" "&" ";" "#" "å" "漢" "-"])]])
                        0 8)))

(def ^:private redirections
  ["> out" ">> out" "2> err" "2>> out" "2>&1" "1>&2" "< in"])

(def ^:private gen-case
  (gen/let [args (gen/vector gen-arg 0 4)
            assigns (gen/vector (gen/tuple (gen/elements ["A" "B"]) (gen/elements ["" "1" "x"])) 0 2)
            exported (gen/elements [nil "" "old"])
            cd? gen/boolean
            dashes? gen/boolean
            code (gen/elements [0 1 7 126 255])
            shape (gen/frequency [[5 (gen/return :redirected)] [1 (gen/return :pipeline)] [1 (gen/return :last-stage)] [1 (gen/return :and-list)]])
            redirs (if (= shape :redirected) (gen/vector (gen/elements redirections) 0 4) (gen/return []))]
    {:args args :assigns assigns :exported exported :cd? cd? :dashes? dashes? :code code :shape shape :redirs redirs}))

(defn- quoted [s] (str "'" s "'"))

(defn- script [{:keys [args assigns exported cd? dashes? code shape redirs]}]
  (str (when exported (str "export A=" exported "\n"))
       (when cd? "cd sub\n")
       (when (= shape :last-stage) "printf 'piped\\n' | ")
       (str/join " " (concat (for [[k v] assigns] (str k "=" v))
                             [(if dashes? "exec -- sh -c" "exec sh -c") (str "\"" (str/escape (str probe code) {\\ "\\\\" \" "\\\"" \$ "\\$"}) "\"") "probe"]
                             (map quoted args)
                             redirs
                             (case shape :pipeline ["| cat"] :and-list ["&& echo after"] [])))
       "\necho next line"))

;; sh hands on a signal its parent ignored, and a test runner may ignore some,
;; so both shells start from the defaults.
(def ^:private clean-signals ["env" "--default-signal"])

(defn- observe
  [shell text]
  (let [dir (str (fs/create-temp-dir {:prefix "skal-exec-"}))]
    (try
      (fs/create-dirs (str dir "/sub"))
      (doseq [d [dir (str dir "/sub")]] (spit (str d "/in") "from file\n"))
      (let [proc (p/process {:cmd (concat clean-signals shell ["-c" text]) :dir dir :in "from stdin\n" :out :string :err :string
                             :extra-env {"XDG_CONFIG_HOME" dir}})
            pid (.pid ^Process (:proc proc))
            r (deref proc 20000 {:exit :timeout})
            own (fn [s] (-> (str s)
                            (str/replace #"pid=(\d+)" (fn [[_ n]] (if (= n (str pid)) "pid=shell" "pid=child")))
                            (str/replace dir "DIR")))]
        {:exit (:exit r) :out (own (:out r)) :err (own (:err r))
         :files (into {} (for [f ["out" "err" "sub/out" "sub/err"] :let [path (str dir "/" f)] :when (fs/exists? path)]
                           [f (own (slurp path))]))})
      (finally (fs/delete-tree dir)))))

(defn- agrees? [{:keys [shape redirs args] :as case}]
  (let [text (script case)
        want (observe ["sh"] text)
        got (observe ["snabb" "-cp" (str root "/src") "-m" "skal.main"] text)]
    (pbt/reached! shape)
    (pbt/reached! (str/includes? (str want) "pid=shell") :own-process)
    (pbt/reached! (str/includes? (str want) "pid=child") :child)
    (pbt/reached! (boolean (some #{""} args)) :empty-arg)
    (pbt/reached! (< (.indexOf ^java.util.List redirs "> out") (.lastIndexOf ^java.util.List redirs "2>&1")) :dup-after-open)
    (or (= want got)
        (do (when (System/getenv "PBT_DEBUG")
              (binding [*out* *err*] (prn {:script text :sh want :skal got})))
            false))))

(deftest exec-is-shs-exec
  (pbt/check! (prop/for-all [c gen-case] (agrees? c))
              {:trials 60 :max-size 30 :seeds [1 2] :ns 'skal.exec-replace-property-test
               :reach #{:redirected :pipeline :last-stage :and-list :own-process :child :empty-arg :dup-after-open}}))
