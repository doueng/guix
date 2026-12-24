#!/usr/bin/env snabb
;; Import follow-ups left in the prose of finished Workers' last messages as
;; follow-up items (T495, the Inbox redesign's migration). Two steps:
;;
;;   snabb dev/import-followups.bb candidates OUT.edn
;;       Read-only. Writes the threads to harvest: Quiet or archived threads
;;       whose last Worker finished done and whose last message names
;;       leftovers, each {:thread :title :worker :section :final}. A reader,
;;       person or investigation Worker, turns it into ITEMS.edn:
;;       [{:thread "T432" :title :why :brief :severity :evidence} ...].
;;
;;   snabb dev/import-followups.bb ITEMS.edn [--report REPORT.html] [--apply]
;;       Without --apply, a dry run: checks each item as a Worker's finish
;;       would (model/finish-followups!), skips one whose thread already has a
;;       follow-up with that title, and writes the report (default
;;       ITEMS.report.html). With --apply it first backs up super.db
;;       (VACUUM INTO <super dir>/backups/super-<time>.db), then files each
;;       item as the owner with :imported true, under a command id made from
;;       its thread and title, so running it again files nothing twice.
;;
;; Imported items show in Needs you marked imported; x on one dismisses it.
(require '[babashka.fs :as fs]
         '[clojure.edn :as edn]
         '[clojure.pprint]
         '[clojure.string :as str]
         '[varv.super.client :as client]
         '[varv.super.model :as model]
         '[varv.sqlite :as sq])

(def leftovers
  "What a last message that names leftovers says (the investigation's regex,
  20261215-105325-687-investigation)."
  #"(?i)not fixed|still open|follow-?ups?|next steps?|you need to|please run|left (?:to do|undone|open)|didn't (?:fix|do)")

(defn- call! [request]
  (let [{:keys [ok error message]} (client/call! request)]
    (when error (throw (ex-info (str (name error) (when message (str ": " message))) {:error error})))
    ok))

(defn candidates
  "The threads whose last done Worker left leftovers in prose."
  []
  (let [{:keys [sections]} (call! {:command :sections :args {:final :full}})]
    (vec (for [{:keys [section threads]} sections
               :when (#{:quiet :archived} section)
               {:keys [id title final final-from execution]} threads
               :when (and (= :done execution) final (re-find leftovers final))]
           {:thread id :title title :worker final-from :section section :final final}))))

(defn- sha [s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes (str s) "UTF-8"))]
    (apply str (map #(format "%02x" %) (take 8 d)))))

(defn command-id [{:keys [thread title]}] (str "import-" (sha (str thread "\n" title))))

(defn plan
  "Each of ITEMS with what the import does with it: :file, or :skip with why."
  [items]
  (vec (for [item items
             :let [t (try (call! {:command :thread :args {:id (:thread item)}}) (catch Exception _ nil))
                   problem (try (model/finish-followups! [:worker "import"] {:followups [(dissoc item :thread)]}) nil
                                (catch clojure.lang.ExceptionInfo e (ex-message e)))]]
         (assoc item :do (cond (nil? t) :skip problem :skip
                               (some #(= (str/trim (str (:title item))) (:title %)) (:followups t)) :skip
                               :else :file)
                :why-not (cond (nil? t) "no such thread" problem problem
                               (some #(= (str/trim (str (:title item))) (:title %)) (:followups t)) "already filed on its thread")))))

(defn- esc [s] (-> (str s) (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;")))

(defn report-html [rows applied backup]
  (str "<!doctype html><meta charset=utf-8><title>Follow-up import</title>"
       "<style>body{font:15px/1.4 Georgia,serif;margin:2em;max-width:70em}td,th{border-bottom:1px solid #ddd;padding:4px 8px;text-align:left;vertical-align:top}.skip{color:#999}</style>"
       "<h1>Follow-up import: " (if applied "applied" "dry run") "</h1>"
       "<p>" (count (filter #(= :file (:do %)) rows)) " to file, " (count (remove #(= :file (:do %)) rows)) " skipped."
       (when backup (str " super.db was backed up to " (esc backup) " first.")) "</p>"
       "<table><tr><th>Thread</th><th>Title</th><th>Severity</th><th>Does</th><th>Why</th><th>Brief</th></tr>"
       (str/join (for [{:keys [thread title severity why brief] :as r} rows]
                   (str "<tr class=" (name (:do r)) "><td>" (esc thread) "</td><td>" (esc title) "</td><td>" (esc (some-> severity name))
                        "</td><td>" (name (:do r)) (when (:why-not r) (str ": " (esc (:why-not r)))) "</td><td>" (esc why) "</td><td>" (esc brief) "</td></tr>")))
       "</table>"))

(defn backup!
  "A copy of the controller's super.db, made with VACUUM INTO so a live store
  copies whole. Returns its path."
  []
  (let [db-file (str (fs/path (client/super-dir) "super.db"))
        out (str (fs/path (client/super-dir) "backups" (str "super-" (str/replace (str (java.time.Instant/now)) #"[:.]" "-") ".db")))
        db (sq/open db-file)]
    (fs/create-dirs (fs/parent out))
    (try (sq/execute! db ["vacuum into ?" out]) (finally (sq/close! db)))
    (when-not (pos? (fs/size out)) (throw (ex-info "the backup is empty" {:out out})))
    out))

(defn apply!
  "File each :file row of ROWS as the owner, marked imported."
  [rows]
  (vec (for [r rows :when (= :file (:do r))]
         (assoc r :id (call! {:command :file-followup! :id (command-id r)
                              :args (assoc (select-keys r [:thread :title :why :brief :severity :evidence]) :imported true)})))))

(defn -main [& args]
  (let [[cmd out] args]
    (cond (= "candidates" cmd)
          (let [cs (candidates)]
            (spit out (with-out-str (clojure.pprint/pprint cs)))
            (println (count cs) "threads to harvest written to" out))

          (and cmd (fs/exists? cmd))
          (let [apply? (some #{"--apply"} args)
                report (or (second (drop-while #(not= "--report" %) args)) (str (str/replace cmd #"\.edn$" "") ".report.html"))
                rows (plan (edn/read-string (slurp cmd)))
                backup (when (and apply? (some #(= :file (:do %)) rows)) (backup!))
                filed (when backup (apply! rows))]
            (spit report (report-html rows (boolean apply?) backup))
            (println (if apply? (str "filed " (count filed)) (str "dry run: would file " (count (filter #(= :file (:do %)) rows))))
                     "of" (count rows) "items; report:" report (if backup (str "; backup: " backup) "")))

          :else
          (do (println "usage: snabb dev/import-followups.bb candidates OUT.edn")
              (println "       snabb dev/import-followups.bb ITEMS.edn [--report REPORT.html] [--apply]")
              (System/exit 2)))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
