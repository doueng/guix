(ns jobhunt.cli
  "jobhunt: the Job Hunt HQ in Notion (T313). See docs/jobhunt.html."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [jobhunt.brief :as brief]
            [jobhunt.cv :as cv]
            [jobhunt.fit :as fit]
            [jobhunt.notion :as n]
            [jobhunt.schema :as schema]
            [jobhunt.sources :as sources]))

(def usage
  "jobhunt: the Job Hunt HQ in Notion (docs/jobhunt.html)

  jobhunt setup HQ-PAGE-LINK   create the five databases under the HQ page (once)
  jobhunt seed                 put the applications under way on the Shortlist
  jobhunt scan [--dry-run] [--max N]  search the job boards, add new roles with fit scores
  jobhunt brief [--no-notify]  write today's Daily Brief page and notify
  jobhunt morning              scan, then brief (the 07:30 timer)
  jobhunt diary [TEXT]         today's diary line; asks for it without TEXT
  jobhunt diary-window         open a small window that asks for it (the 21:30 timer)
  jobhunt status               the HQ's links and row counts")

(defn today [] (str (java.time.LocalDate/now)))

(defn day-title [d]
  (.format (java.time.LocalDate/parse d) (java.time.format.DateTimeFormatter/ofPattern "EEE d MMM yyyy")))

(defn hq [] (or (schema/load-hq) (throw (ex-info "No HQ yet: run jobhunt setup HQ-PAGE-LINK first." {}))))

;; Dedupe: a role is known by its link and by company and title.

(defn norm-url [u]
  (when-not (str/blank? u)
    (-> (str/lower-case (str/trim u))
        (str/replace #"^https?://(www\.)?" "")
        (str/replace #"[?#].*$" "")
        (str/replace #"/+$" ""))))

(defn norm-name [company role]
  (str (str/replace (str/lower-case (str company)) #"[^a-z0-9]+" "") "|"
       (str/replace (str/lower-case (str role)) #"[^a-z0-9]+" "")))

(defn role-keys [{:keys [company role url]}]
  (cond-> #{(norm-name company role)} (norm-url url) (conj (norm-url url))))

(defn seen-file [] (str (fs/expand-home "~/.local/state/jobhunt/seen.edn")))

(defn load-seen []
  (let [f (seen-file)] (if (fs/exists? f) (edn/read-string (slurp f)) #{})))

(defn save-seen! [s]
  (fs/create-dirs (fs/parent (seen-file)))
  (spit (seen-file) (pr-str (into (sorted-set) s))))

(defn shortlist-keys [rows]
  (into #{} (mapcat #(role-keys {:company (get % "Company") :role (get % "Role") :url (get % "Link")})) rows))

(defn pick-new
  "From scanned roles: the ones worth showing (an engineering title, a place
  the person can work, at least min-fit) that are not known yet, best first,
  at most max-new, two per company, one per company and title."
  [cv roles known {:keys [min-fit max-new]}]
  (->> roles
       (filter #(fit/title-ok? (:role %)))
       (filter fit/location-ok?)
       (remove #(some known (role-keys %)))
       (map #(fit/assess cv %))
       (filter #(>= (:fit %) (or min-fit 6)))
       (sort-by (juxt #(- (:fit %)) #(str (:company %))))
       (reduce (fn [acc r]
                 (if (or (some (:keys acc) (role-keys r))
                         (<= 2 (get-in acc [:per (str/lower-case (str (:company r)))] 0)))
                   acc
                   (-> acc (update :roles conj r) (update :keys into (role-keys r))
                       (update-in [:per (str/lower-case (str (:company r)))] (fnil inc 0)))))
               {:roles [] :keys #{} :per {}})
       :roles
       (take (or max-new 12))
       vec))

(defn shortlist-props [r]
  {"Company" [:title (:company r)]
   "Role" [:text (:role r)]
   "Link" [:url (:url r)]
   "Pay" [:text (or (:pay r) "")]
   "Location" [:text (or (:location r) "")]
   "What they want" [:text (or (:wants r) "")]
   "My proof" [:text (str/join "\n" (map #(str "• " %) (:proof r)))]
   "My gaps" [:text (if (seq (:gaps r)) (str/join ", " (:gaps r)) "None found in the advert")]
   "Fit" [:number (:fit r)]
   "Status" [:status (or (:status r) "New")]
   "Source" [:select (:source r)]
   "Found" [:date (today)]
   "Notes" [:text (or (:notes r) "")]})

(defn add-roles! [h roles]
  (let [ds (schema/ds h :shortlist)]
    (doseq [r roles] (n/create-row! ds (shortlist-props r)))
    (save-seen! (into (load-seen) (mapcat role-keys roles)))))

(defn seed! []
  (let [h (hq)
        known (shortlist-keys (schema/rows h :shortlist))
        rows (edn/read-string (slurp (io/resource "jobhunt/shortlist-seed.edn")))
        new (remove #(some known (role-keys %)) rows)]
    (add-roles! h new)
    (println "Seeded" (count new) "of" (count rows) "roles.")))

(defn scan! [{:keys [dry-run max]}]
  (let [h (when-not dry-run (hq))
        config (cond-> (sources/load-config) max (assoc :max-new max))
        cv (cv/load-cv)
        {:keys [roles errors]} (sources/collect config)
        known (into (load-seen) (when h (shortlist-keys (schema/rows h :shortlist))))
        new (pick-new cv roles known config)]
    (binding [*out* *err*] (doseq [e errors] (println "source failed:" e)))
    (println (str "Scanned " (count roles) " roles; " (count new) " new worth a look."))
    (doseq [r new] (println (str "  " (:fit r) "/10  " (:company r) ", " (:role r) "  " (:url r))))
    (when-not dry-run (add-roles! h new))
    {:new-count (count new) :errors errors}))

(defn notify! [title body]
  (try (p/shell {:continue true :out :discard :err :discard :in ""}
                "notify-send" "-a" "Job Hunt" "-t" "30000" title body)
       (catch Exception _ nil)))

(defn brief! [{:keys [no-notify new-count errors]}]
  (let [h (hq)
        d (today)
        data {:today d
              :roles (brief/top-roles (schema/rows h :shortlist))
              :replies (brief/replies (schema/rows h :offers))
              :post (brief/to-post (schema/rows h :content) d (:post-ideas (sources/load-config)))
              :new-count new-count :errors errors}
        bds (schema/ds h :brief)
        old (filter #(= d (some-> (get % "Date") (subs 0 10))) (schema/rows h :brief))
        _ (doseq [o old] (n/api :patch (str "v1/pages/" (:id o)) {:in_trash true}))
        page (n/create-row! bds {"Brief" [:title (str "Brief for " (day-title d))] "Date" [:date d]}
                            (brief/markdown data))]
    (println (brief/summary data))
    (println (:url page))
    (when-not no-notify (notify! "Job Hunt: today's brief" (str (brief/summary data) "\nIn Notion: Job Hunt HQ, Daily Brief")))
    page))

(defn morning! []
  (let [scan (try (scan! {})
                  (catch Exception e
                    (binding [*out* *err*] (println "scan failed:" (ex-message e)))
                    {:new-count 0 :errors [(str "scan: " (ex-message e))]}))]
    (brief! scan)))

(defn diary! [text]
  (let [h (hq)
        line (or (not-empty (str/trim (str text)))
                 (do (println "One line about today (Enter to save, empty to skip):")
                     (print "> ") (flush)
                     (some-> (read-line) str/trim not-empty)))]
    (if-not line
      (println "Nothing written.")
      (let [ds (schema/ds h :diary)
            d (today)
            existing (first (filter #(= d (some-> (get % "Date") (subs 0 10))) (schema/rows h :diary)))]
        (if existing
          (n/update-row! (:id existing) {"Entry" [:text (str (get existing "Entry") " " line)]})
          (n/create-row! ds {"Day" [:title (day-title d)] "Date" [:date d] "Entry" [:text line]}))
        (println "Saved to the Diary.")))))

(defn hyprland-env
  "The person's Hyprland session, for a timer that runs without it: the
  oldest instance hyprctl lists."
  []
  (if (System/getenv "WAYLAND_DISPLAY")
    {}
    (try (let [i (first (sort-by :time (json/parse-string (:out (p/sh "hyprctl" "-j" "instances")) true)))]
           (if i {"HYPRLAND_INSTANCE_SIGNATURE" (:instance i) "WAYLAND_DISPLAY" (:wl_socket i)} {}))
         (catch Exception _ {}))))

(defn diary-window! []
  (let [env (hyprland-env)
        self (str (or (some-> (System/getProperty "babashka.file") fs/real-path)
                      (fs/expand-home "~/.local/bin/jobhunt")))]
    (if (or (System/getenv "WAYLAND_DISPLAY") (get env "WAYLAND_DISPLAY"))
      @(p/process ["setsid" "-f" "ghostty" "--gtk-single-instance=false" "--class=dev.engstrand.JobhuntDiary"
                   "--title=Diary: one line about today" "--window-decoration=false"
                   "--confirm-close-surface=false" "--wait-after-command=false"
                   "-e" self "diary"]
                  {:extra-env env :out :discard :err :discard :in ""})
      (notify! "Job Hunt: diary" "One line about today? Run: jobhunt diary \"...\""))))

(defn status! []
  (let [h (hq)]
    (println (str "HQ page: https://www.notion.so/" (:hq-page h)))
    (doseq [d schema/databases]
      (println (format "%-17s %4d rows  %s" (:title d) (count (n/query-all (schema/ds h (:key d)) nil)) (get-in h [:dbs (:key d) :url]))))))

(defn -main [& args]
  (let [[cmd & more] args
        flag? (set more)]
    (try
      (case cmd
        "setup" (let [h (schema/setup! (or (first more) (throw (ex-info usage {}))))]
                  (println "HQ ready:" (count (:dbs h)) "databases. Saved" (schema/hq-file)))
        "seed" (seed!)
        "scan" (scan! {:dry-run (flag? "--dry-run")
                       :max (some->> (drop-while #(not= "--max" %) more) second parse-long)})
        "brief" (brief! {:no-notify (flag? "--no-notify")})
        "morning" (morning!)
        "diary" (diary! (str/join " " more))
        "diary-window" (diary-window!)
        "status" (status!)
        (println usage))
      (catch clojure.lang.ExceptionInfo e
        (binding [*out* *err*] (println "jobhunt:" (ex-message e)))
        (System/exit 1)))))
