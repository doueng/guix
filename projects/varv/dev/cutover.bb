#!/usr/bin/env snabb
;; Switch the running varv from ~/guix/desktop/build/varv to this checkout
;; (T359), and back. Run it from a plain terminal, not from a varv session:
;; it stops varv-super and varv-host, which end the Router and every Worker
;; session until they start again (their threads, state and runs stay; the
;; controller reopens the Workers).
;;
;;   bb ~/projects/varv/dev/cutover.bb check     what it would do; changes nothing
;;   bb ~/projects/varv/dev/cutover.bb run       stop, sync, switch the links, start, verify,
;;                                               then land the guix side (bookmark varv-cutover-guix)
;;   bb ~/projects/varv/dev/cutover.bb rollback  stop, links back to ~/guix, start, verify
;;
;; The links it switches: ~/.local/bin/varv and wf, ~/.config/varv/init.clj.
;; State (~/.local/share/bbh, ~/.local/state/bbh) is not touched. What it
;; changed is kept in ~/.local/state/varv-cutover.edn for rollback.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(def home (str (fs/home)))
(def repo (str (fs/parent (fs/parent (fs/real-path *file*)))))
(def guix (or (System/getenv "VARV_GUIX") (str home "/guix")))
(def record (str home "/.local/state/varv-cutover.edn"))

;; link -> [target in this repo, target in guix], relative as stow makes them.
(def links
  [[(str home "/.local/bin/varv") "../../projects/varv/bin/varv" "../../guix/desktop/bin/varv"]
   [(str home "/.local/bin/wf") "../../projects/varv/bin/wf" "../../guix/desktop/bin/wf"]
   [(str home "/.config/varv/init.clj") "../../projects/varv/config/init.clj" "../../guix/desktop/configs/varv/init.clj"]])

(defn say [& xs] (apply println "cutover:" xs) (flush))

(defn die [& xs] (apply say xs) (System/exit 1))

(def clean-env
  (apply dissoc (into {} (System/getenv)) ["WF_RUN" "VARV_SUPER_TOKEN" "VARV_ROLE" "BBH_SUPER_TOKEN" "BBH_ROLE"]))

(defn run
  "Run ARGV; {:exit :out :err}."
  [opts & argv]
  (apply p/shell (merge {:continue true :out :string :err :string :env clean-env} opts) argv))

(defn run-ok [opts & argv]
  (let [r (apply run opts argv)]
    (when-not (zero? (:exit r)) (die (str/join " " argv) "failed:" (str/trim (str (:err r) (:out r)))))
    (str/trim (:out r))))

(defn target [link] (try (str (fs/read-link link)) (catch Exception _ nil)))

(defn real [p] (try (str (fs/real-path p)) (catch Exception _ nil)))

(defn guix-q [revset]
  (str/trim (:out (run {:dir guix} "jj" "--ignore-working-copy" "log" "--no-graph" "-r" revset "-T" "commit_id.short() ++ \" \""))))

(defn where-links []
  (for [[link mine theirs] links
        :let [t (target link)]]
    [link (cond (= t mine) :varv (= t theirs) :guix :else t)]))

(defn herd [& args] (apply run {} "herd" args))

(defn main-pid [service]
  (some->> (:out (herd "status" service)) (re-find #"Main PID: (\d+)") second))

(defn cmdline [pid]
  (try (str/replace (slurp (str "/proc/" pid "/cmdline")) "\u0000" " ") (catch Exception _ "")))

(defn super-port-file []
  (first (filter fs/exists? [(str home "/.local/share/varv/super/port") (str home "/.local/share/bbh/super/port")])))

(defn wait-for [what ms pred]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop []
      (cond (pred) true
            (> (System/currentTimeMillis) end) (do (say what "did not happen in" (quot ms 1000) "s") false)
            :else (do (Thread/sleep 1000) (recur))))))

(defn smoke!
  "This checkout's varv and wf start."
  []
  (let [v (run {} (str repo "/bin/varv") "super" "help")
        w (run {} (str repo "/bin/wf") "--help")]
    (when-not (and (str/includes? (:out v) "varv super serve") (str/includes? (:out w) "wf start"))
      (die "this checkout's bin/varv or bin/wf does not start:" (:err v) (:err w)))))

(defn check
  "Refuse, saying why, when the switch should not run now."
  [direction]
  (when (or (System/getenv "VARV_ROLE") (System/getenv "VARV_SUPER_TOKEN") (System/getenv "BBH_ROLE"))
    (die "run this from a plain terminal, not from a varv session: stopping varv-host would end this process"))
  (doseq [[link w] (where-links)] (say (format "%-45s %s" link (if (keyword? w) (str "-> " (name w)) (str "-> " w " (neither)")))))
  ;; A rollback runs from any state, such as a cutover cut short.
  (when (and (= direction :varv) (not= #{:guix} (set (map second (where-links)))))
    (die "the links are not all on guix; nothing done"))
  (when (= direction :varv)
    (when-not (fs/exists? (str repo "/bb.edn")) (die "no bb.edn in" repo))
    (let [st (run-ok {:dir repo} "jj" "status")]
      (when (str/includes? st "conflict") (die "this checkout has conflicts:" st)))
    (when (str/blank? (guix-q "present(varv-cutover-guix)"))
      (die "no bookmark varv-cutover-guix in" guix "- the guix side of the switch is missing"))
    (when (str/blank? (guix-q "description(substring:\"varv runs in either layout, inside guix or as its own repo\") & ::default@"))
      (die "guix's line does not yet have T359's change that lets varv run from its own repo; land it first")))
  (say "varv-super pid" (main-pid "varv-super") "varv-host pid" (main-pid "varv-host"))
  true)

(defn point! [side]
  (let [old (into {} (for [[link] links] [link (target link)]))]
    (doseq [[link mine theirs] links
            :let [t (if (= side :varv) mine theirs)]]
      (fs/create-dirs (fs/parent link))
      (let [tmp (str link ".cutover-tmp")]
        (fs/delete-if-exists tmp)
        (fs/create-sym-link tmp t)
        (fs/move tmp link {:replace-existing true :atomic-move true}))
      (say "linked" link "->" t))
    old))

(defn stop! []
  (say "stopping varv-super and varv-host")
  (herd "stop" "varv-super")
  (herd "stop" "varv-host"))

(defn start-and-verify!
  "Start both services and check they run code from SIDE's checkout."
  [side]
  (say "starting varv-host and varv-super")
  (herd "start" "varv-host")
  (herd "start" "varv-super")
  (let [root (if (= side :varv) (str repo "/bb.edn") (str guix "/desktop/build/varv/bb.edn"))
        ok (and (wait-for "varv-host running from the new code" 60000 #(some-> (main-pid "varv-host") cmdline (str/includes? root)))
                (wait-for "varv-super running from the new code" 60000 #(some-> (main-pid "varv-super") cmdline (str/includes? root)))
                (wait-for "the controller answering" 90000
                          #(and (super-port-file)
                                (zero? (:exit (run {} (str home "/.local/bin/varv") "super" "list"))))))]
    (when ok (say "varv runs from" (fs/parent root)))
    ok))

(defn land-guix! []
  (say "landing the guix side (varv-cutover-guix) on" guix)
  (run-ok {:dir guix} "jj" "rebase" "-r" "varv-cutover-guix" "-d" "default@-")
  (run-ok {:dir guix} "jj" "rebase" "-r" "default@" "-d" "varv-cutover-guix")
  (let [id (guix-q "varv-cutover-guix")]
    (run-ok {:dir guix} "jj" "bookmark" "delete" "varv-cutover-guix")
    (when (seq (guix-q "conflicts() & (default@ | default@-)"))
      (say "the guix side landed with conflicts; resolve them in" guix "(jj status). varv itself is fine."))
    (str/trim id)))

(defn cutover! []
  (check :varv)
  (say "syncing varv commits that landed in guix since the export")
  (let [r (run {:dir repo} "snabb" "dev/split.bb" "sync")]
    (println (str/trim (str (:out r) (:err r))))
    (when-not (zero? (:exit r)) (die "the sync failed; nothing switched, varv still runs from guix")))
  (smoke!)
  (stop!)
  (let [old (point! :varv)]
    (spit record (pr-str {:at (str (java.time.Instant/now)) :links old}))
    (if (start-and-verify! :varv)
      (let [id (land-guix!)]
        (spit record (pr-str {:at (str (java.time.Instant/now)) :links old :guix-commit id}))
        (let [w (run {:dir guix} "snabb" "desktop/build/checks/varv-wiring.bb")]
          (println (str/trim (:out w))))
        (say "done. varv runs from" repo "; to undo: bb" (str repo "/dev/cutover.bb") "rollback"))
      (do (say "the new varv did not come up; rolling back")
          (stop!)
          (point! :guix)
          (start-and-verify! :guix)
          (die "rolled back; varv runs from guix again. Logs: herd status varv-super, ~/.local/state/shepherd")))))

(defn rollback! []
  (check :guix)
  (stop!)
  (point! :guix)
  (if (start-and-verify! :guix)
    (let [{:keys [guix-commit]} (try (edn/read-string (slurp record)) (catch Exception _ nil))]
      (say "done. varv runs from" (str guix "/desktop/build/varv"))
      (when guix-commit
        (say "the guix side is still landed as" guix-commit "- make home would link this checkout again. Undo it with:")
        (say (str "  jj -R " guix " revert -r " guix-commit " --insert-after default@-"))))
    (die "varv did not come up from guix either; see herd status varv-super")))

(case (first *command-line-args*)
  "check" (do (check :varv) (smoke!) (say "ready: run would switch the links above to" repo))
  "run" (cutover!)
  "rollback" (rollback!)
  (do (println "usage: snabb dev/cutover.bb check | run | rollback") (System/exit 2)))
