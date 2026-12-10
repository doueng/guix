#!/usr/bin/env snabb
;; bbh -> varv state migration. Run it yourself, after the varv code
;; has landed and `make home` installed it, with no Worker mid-task:
;;
;;   bb desktop/build/varv/migrate.bb plan       what it would do, changes nothing
;;   bb desktop/build/varv/migrate.bb migrate    stop bbh, move its folders, start varv
;;   bb desktop/build/varv/migrate.bb verify     the folders, the counts and the services
;;   bb desktop/build/varv/migrate.bb rollback   stop varv, move the folders back
;;
;; migrate stops the controller and the session host (herd stop bbh-host,
;; bbh-super), renames each of ~/.local/share/bbh, ~/.local/state/bbh and
;; ~/.cache/bbh to varv in place (a rename on one filesystem, so 4 GB moves
;; at once and open files stay valid) and leaves bbh as a link to varv, so
;; every absolute path already recorded in threads, workflows, jj workspaces
;; and Claude Code sessions still resolves. It writes a journal beside the
;; data, then starts varv-super and varv-host. Nothing is copied or deleted.
;;
;; HERD overrides the herd command and HOME the home, for the tests
;; (desktop/build/varv/test/migrate_test.bb).
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.pprint :refer [pprint]]
         '[clojure.string :as str])

(def home (or (System/getenv "HOME") (System/getProperty "user.home")))
(def herd (or (System/getenv "HERD") "herd"))

(def bases
  "Each folder that holds a bbh tree, with what it keeps."
  [[(or (not-empty (System/getenv "XDG_DATA_HOME")) (str home "/.local/share")) "threads, conversations, workspaces, history"]
   [(or (not-empty (System/getenv "XDG_STATE_HOME")) (str home "/.local/state")) "inbox, workflows and their evidence, Tern's port"]
   [(or (not-empty (System/getenv "XDG_CACHE_HOME")) (str home "/.cache")) "fingerprints and builder status"]])

(defn old-dir [base] (str (fs/path base "bbh")))
(defn new-dir [base] (str (fs/path base "varv")))
(defn journal-file [] (str (fs/path (ffirst bases) "varv" "bbh-migration.edn")))

(defn state-of
  "Where BASE stands: :old (only a real bbh), :done (a real varv and bbh links
  to it), :fresh (neither), or :conflict with why."
  [base]
  (let [old (old-dir base) new (new-dir base)
        old-link? (fs/sym-link? old) old-real? (and (fs/directory? old) (not old-link?))
        new-real? (and (fs/directory? new) (not (fs/sym-link? new)))]
    (cond (and old-real? (not (fs/exists? new))) :old
          (and old-real? new-real? (empty? (fs/list-dir new))) :old
          (and new-real? old-link? (= "varv" (str (fs/read-link old)))) :done
          (and new-real? (not (fs/exists? old))) :done-no-link
          (and (not (fs/exists? old)) (not (fs/exists? new))) :fresh
          :else :conflict)))

(defn count-tree
  "Files and bytes under DIR, following no links."
  [dir]
  (if-not (fs/directory? dir)
    {:files 0 :bytes 0}
    (let [n (atom 0) b (atom 0)]
      (fs/walk-file-tree dir {:visit-file (fn [path attrs]
                                            (swap! n inc)
                                            (swap! b + (.size attrs))
                                            :continue)
                              :visit-file-failed (fn [_ _] :continue)})
      {:files @n :bytes @b})))

(defn counts
  "What verify compares: threads and Workers in the inbox file, conversations,
  workflow runs, and file counts per tree."
  [dir-of]
  (let [data (dir-of (first (nth bases 0))) state (dir-of (first (nth bases 1)))
        n (fn [d] (if (fs/directory? d) (count (fs/list-dir d)) 0))]
    {:conversations (n (fs/path data "conversations"))
     :workspaces (n (fs/path data "super" "workspaces"))
     :workflow-runs (n (fs/path state "workflows"))
     :trees (into {} (for [[base _] bases] [base (:files (count-tree (dir-of base)))]))}))

(defn herd! [& args]
  (let [r (apply p/shell {:continue true :out :string :err :string} herd args)]
    (println (str "  " herd " " (str/join " " args) ": " (str/trim (str (:out r) (:err r)))))
    r))

(defn running? [service]
  (let [r (p/shell {:continue true :out :string :err :string} herd "status" service)]
    (and (zero? (:exit r)) (re-find #"(?i)it is (running|started)|status: running" (:out r)))))

(defn atomic-move! [from to]
  (java.nio.file.Files/move (fs/path from) (fs/path to)
                            (into-array java.nio.file.CopyOption [java.nio.file.StandardCopyOption/ATOMIC_MOVE])))

(defn plan []
  (println "bbh -> varv migration")
  (doseq [[base what] bases]
    (let [s (state-of base)]
      (println (format "  %-40s %s (%s)" (old-dir base)
                       (case s
                         :old (str "moves to " (new-dir base) ", bbh left as a link")
                         :done "already moved"
                         :done-no-link "moved; the bbh link is missing and will be made"
                         :fresh "nothing there"
                         :conflict (str "CONFLICT: both " (old-dir base) " and a non-empty " (new-dir base) " exist; sort it out by hand"))
                       what))))
  (println "  services: herd stop bbh-host bbh-super, then herd start varv-super varv-host"))

(defn migrate []
  (plan)
  (when (some #(= :conflict (state-of (first %))) bases)
    (binding [*out* *err*] (println "migrate: a conflict above; nothing changed"))
    (System/exit 2))
  (when-not (fs/exists? (str home "/.local/bin/varv"))
    (binding [*out* *err*] (println "migrate: ~/.local/bin/varv is missing: run make home first; nothing changed"))
    (System/exit 2))
  (let [before (counts old-dir)]
    (println "stopping bbh")
    (doseq [s ["bbh-host" "bbh-super"]] (herd! "stop" s))
    (Thread/sleep 1000)
    (println "moving")
    (let [moved (doall
                 (for [[base _] bases
                       :let [s (state-of base) old (old-dir base) new (new-dir base)]
                       :when (#{:old :done-no-link} s)]
                   (do (when (= :old s)
                         (when (fs/exists? new) (fs/delete new))
                         (atomic-move! old new))
                       (fs/create-sym-link old "varv")
                       (println (str "  " old " -> " new ", link left"))
                       base)))]
      (fs/create-dirs (fs/parent (journal-file)))
      (spit (journal-file) (with-out-str (pprint {:moved (vec moved) :at (str (java.time.Instant/now)) :before before})))
      (println "journal:" (journal-file)))
    (println "starting varv")
    (doseq [s ["varv-super" "varv-host"]] (herd! "start" s))
    (println "done; check with: snabb desktop/build/varv/migrate.bb verify")))

(defn verify []
  (let [j (when (fs/exists? (journal-file)) (edn/read-string (slurp (journal-file))))
        after (counts new-dir)
        checks (concat
                (for [[base _] bases :let [s (state-of base)]]
                  [(str (new-dir base) " holds the data and " (old-dir base) " links to it") (#{:done :fresh} s) s])
                (when j
                  [["as many conversations as before" (= (get-in j [:before :conversations]) (:conversations after))
                    [(get-in j [:before :conversations]) (:conversations after)]]
                   ["as many workflow runs as before" (= (get-in j [:before :workflow-runs]) (:workflow-runs after))
                    [(get-in j [:before :workflow-runs]) (:workflow-runs after)]]
                   ["no files lost in any tree" (every? (fn [[base n]] (>= (get-in after [:trees base] 0) n)) (get-in j [:before :trees]))
                    [(get-in j [:before :trees]) (:trees after)]]])
                [["varv-super runs" (running? "varv-super") nil]
                 ["varv-host runs" (running? "varv-host") nil]])]
    (doseq [[label ok detail] checks]
      (println (if ok "PASS" "FAIL") label (if (and detail (not ok)) (pr-str detail) "")))
    (when-not j (println "note: no journal at" (journal-file) "(nothing was migrated by this script)"))
    (System/exit (if (every? second checks) 0 1))))

(defn rollback []
  (println "stopping varv")
  (doseq [s ["varv-host" "varv-super"]] (herd! "stop" s))
  (Thread/sleep 1000)
  (doseq [[base _] bases
          :let [old (old-dir base) new (new-dir base)]
          :when (and (fs/sym-link? old) (fs/directory? new) (not (fs/sym-link? new)))]
    (fs/delete old)
    (atomic-move! new old)
    (println (str "  " new " -> " old)))
  ;; varv reads the bbh folders while no varv one exists (varv.sysenv/app-dir),
  ;; so the same services run on the old folders again.
  (println "starting varv on the bbh folders")
  (doseq [s ["varv-super" "varv-host"]] (herd! "start" s))
  (println "folders are back under bbh, and varv runs on them. To go back to the bbh code as well: guix home roll-back, then herd restart bbh-super bbh-host"))

(case (first *command-line-args*)
  "plan" (plan)
  "migrate" (migrate)
  "verify" (verify)
  "rollback" (rollback)
  (do (println "usage: snabb desktop/build/varv/migrate.bb plan|migrate|verify|rollback")
      (System/exit 2)))
