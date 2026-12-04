(ns jobhunt.schema
  "The Job Hunt HQ's five databases, their properties and their views, and
  setup!, which creates them under the HQ page once and records their ids in
  ~/.config/jobhunt/hq.edn."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [jobhunt.notion :as n]))

(defn- status [& groups]
  {:type "status"
   :status {:options (vec (for [[group names color] groups, nm names]
                            {:name nm :group group :color color}))}})

(defn- select [& names] {:type "select" :select {:options (mapv (fn [nm] {:name nm}) names)}})

(def text {:type "rich_text" :rich_text {}})
(def url {:type "url" :url {}})
(def date {:type "date" :date {}})
(defn- number [fmt] {:type "number" :number {:format fmt}})

(def shortlist-statuses
  {:open ["New" "To apply" "Drafted"] :active ["Applied" "Interviewing" "Offer"] :closed ["Rejected" "Not for me"]})

(def databases
  "In the order they appear on the HQ page."
  [{:key :brief :title "Daily Brief" :icon "☀️"
    :description "Written at 07:30 each morning: the top 3 roles to apply for, who to reply to and what to post."
    :properties {"Brief" {:type "title" :title {}} "Date" date}
    :views [{:name "Latest" :type "table" :sorts [{:property "Date" :direction "descending"}]}]}
   {:key :shortlist :title "Job Shortlist" :icon "🎯"
    :description "Roles worth applying for. The morning scan adds new ones with a fit score; set Status as you go."
    :properties {"Company" {:type "title" :title {}}
                 "Role" text "Link" url "Pay" text "Location" text
                 "What they want" text "My proof" text "My gaps" text
                 "Fit" (number "number")
                 "Status" (status ["To-do" (:open shortlist-statuses) "blue"]
                                  ["In progress" (:active shortlist-statuses) "yellow"]
                                  ["Complete" (:closed shortlist-statuses) "gray"])
                 "Source" (select "Company board" "HN Who is hiring" "Remotive" "We Work Remotely" "Referral" "Manual")
                 "Found" date "Notes" text}
    :views [{:name "Best fit" :type "table"
             :filter {:or (for [s (:open shortlist-statuses)] {:property "Status" :status {:equals s}})}
             :sorts [{:property "Fit" :direction "descending"} {:property "Found" :direction "descending"}]}
            {:name "Pipeline" :type "board" :group-by "Status"}
            {:name "All" :type "table" :sorts [{:property "Found" :direction "descending"}]}]}
   {:key :offers :title "Offer Inbox" :icon "📬"
    :description "Anyone who DMs, emails or introduces you: who they are, what they said, and the next step."
    :properties {"Who" {:type "title" :title {}}
                 "Company" text "Channel" (select "LinkedIn" "Email" "Intro" "X" "Recruiter" "Other")
                 "What they said" text "Next step" text
                 "Status" (status ["To-do" ["Needs reply"] "red"]
                                  ["In progress" ["Waiting on them" "Call booked"] "yellow"]
                                  ["Complete" ["Done" "Declined"] "gray"])
                 "Received" date "Due" date "Link" url}
    :views [{:name "Needs reply" :type "table"
             :filter {:property "Status" :status {:equals "Needs reply"}}
             :sorts [{:property "Received" :direction "ascending"}]}
            {:name "By status" :type "board" :group-by "Status"}]}
   {:key :content :title "Content Calendar" :icon "🗓️"
    :description "What you post and how it did: post, link, date, views and saves."
    :properties {"Post" {:type "title" :title {}}
                 "Link" url "Date" date "Views" (number "number") "Saves" (number "number")
                 "Platform" (select "LinkedIn" "X" "Blog" "GitHub" "Other")
                 "Status" (status ["To-do" ["Idea" "Drafted"] "gray"]
                                  ["In progress" ["Scheduled"] "yellow"]
                                  ["Complete" ["Posted"] "green"])}
    :views [{:name "Calendar" :type "calendar" :date "Date"}
            {:name "Next up" :type "table"
             :filter {:property "Status" :status {:does_not_equal "Posted"}}
             :sorts [{:property "Date" :direction "ascending"}]}
            {:name "Results" :type "table"
             :filter {:property "Status" :status {:equals "Posted"}}
             :sorts [{:property "Views" :direction "descending"}]}]}
   {:key :diary :title "Diary" :icon "📓"
    :description "One line a night on what happened that day; jobhunt asks at 21:30."
    :properties {"Day" {:type "title" :title {}} "Date" date "Entry" text}
    :views [{:name "Recent" :type "table" :sorts [{:property "Date" :direction "descending"}]}
            {:name "Calendar" :type "calendar" :date "Date"}]}])

(defn hq-file [] (str (fs/expand-home "~/.config/jobhunt/hq.edn")))

(defn load-hq []
  (let [f (hq-file)]
    (when (fs/exists? f) (edn/read-string (slurp f)))))

(defn page-id
  "The 32-hex id at the end of a Notion page link, or the id itself."
  [s]
  (let [hex (re-find #"[0-9a-f]{32}" (str/replace (str/lower-case (str s)) #"-" ""))]
    (or hex (throw (ex-info (str "Not a Notion page link or id: " s) {})))))

(defn- view-body [db ds props v]
  (let [pid #(or (get-in props [(keyword %) :id]) (throw (ex-info (str "no property " %) {})))]
    (cond-> {:database_id db :data_source_id ds :name (:name v) :type (:type v)}
      (:filter v) (assoc :filter (:filter v))
      (:sorts v) (assoc :sorts (:sorts v))
      (= "board" (:type v)) (assoc :configuration {:type "board"
                                                     :group_by {:type "status" :property_id (pid (:group-by v))
                                                                :group_by "option" :sort {:type "manual"}}})
      (= "calendar" (:type v)) (assoc :configuration {:type "calendar" :date_property_id (pid (:date v))}))))

(defn create-database! [hq-page {:keys [title icon description properties views]}]
  (let [db (n/api :post "v1/databases"
                  {:parent {:type "page_id" :page_id hq-page}
                   :title (n/text title)
                   :description (n/text description)
                   :icon {:type "emoji" :emoji icon}
                   :is_inline true
                   :initial_data_source {:properties properties}})
        db-id (:id db)
        ds-id (get-in db [:data_sources 0 :id])
        props (:properties (n/api :get (str "v1/data_sources/" ds-id)))
        default-views (:results (n/api :get (str "v1/views?database_id=" db-id)))]
    (doseq [v views] (n/api :post "v1/views" (view-body db-id ds-id props v)))
    ;; Notion's own table would come first on the HQ page; ours replace it.
    (doseq [v default-views] (n/api :delete (str "v1/views/" (:id v))))
    {:database db-id :data-source ds-id :url (:url db)}))

(defn setup!
  "Create the five databases under the HQ page, unless hq.edn says they
  exist. Returns the HQ map it saved."
  [hq-link]
  (or (load-hq)
      (let [hq-page (page-id hq-link)
            dbs (into {} (for [d databases] [(:key d) (create-database! hq-page d)]))
            hq {:hq-page hq-page :dbs dbs}]
        (fs/create-dirs (fs/parent (hq-file)))
        (spit (hq-file) (pr-str hq))
        hq)))

(defn ds [hq k] (or (get-in hq [:dbs k :data-source]) (throw (ex-info "Run jobhunt setup first." {}))))

(defn rows
  "Every row of database k with all its properties."
  [hq k]
  (n/query-all (ds hq k) (keys (:properties (first (filter #(= k (:key %)) databases))))))
