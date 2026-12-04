(ns jobhunt.brief
  "The morning brief: from the Shortlist, Offer Inbox and Content Calendar
  rows, the three roles to apply for, who to reply to and what to post,
  as Notion Markdown and as a one-notification summary."
  (:require [clojure.string :as str]))

(def open-statuses #{"New" "To apply" "Drafted"})

(defn top-roles
  "Three open roles at three companies: drafted applications first, since
  they are nearly sent, then the best fit, then the newest."
  [shortlist]
  (->> shortlist
       (filter #(open-statuses (get % "Status")))
       (sort-by #(str (get % "Found")) #(compare %2 %1))
       ;; sort-by is stable, so the newest stays first among equals.
       (sort-by (juxt #(if (= "Drafted" (get % "Status")) 0 1)
                      #(- (or (get % "Fit") 0))))
       (reduce (fn [acc r] (if (some #(= (get % "Company") (get r "Company")) acc) acc (conj acc r))) [])
       (take 3)
       vec))

(defn replies
  "Offer Inbox rows that need a reply, oldest first."
  [offers]
  (->> offers
       (filter #(= "Needs reply" (get % "Status")))
       (sort-by #(or (get % "Due") (get % "Received") "9999"))
       vec))

(defn to-post
  "Posts due today or overdue and not posted; when none, the next planned
  one; when the calendar is empty, an idea for the day."
  [content today ideas]
  (let [open (remove #(= "Posted" (get % "Status")) content)
        due (filter #(when-let [d (get % "Date")] (<= (compare (subs d 0 10) today) 0)) open)
        next-up (first (sort-by #(or (get % "Date") "9999") open))]
    (cond (seq due) {:posts (vec due)}
          next-up {:posts [next-up]}
          (seq ideas) {:idea (nth ideas (mod (.toEpochDay (java.time.LocalDate/parse today)) (count ideas)))}
          :else {})))

(defn- link [title url] (if (str/blank? url) title (str "[" title "](" url ")")))

(defn markdown [{:keys [today roles replies post new-count errors]}]
  (str/join
   "\n"
   (concat
    [(str "## Apply today")]
    (if (seq roles)
      (for [[i r] (map-indexed vector roles)]
        (str (inc i) ". **" (link (str (get r "Company") ", " (get r "Role")) (get r "Link")) "**, fit " (get r "Fit") "/10"
             (when-let [s (get r "Status")] (str " (" s ")"))
             (when-let [pay (not-empty (get r "Pay"))] (str ", " pay))
             (when-let [g (not-empty (get r "My gaps"))] (str "\n   Gaps: " g))))
      ["No open roles on the Shortlist."])
    ["" "## Reply to"]
    (if (seq replies)
      (for [o replies]
        (str "- **" (get o "Who") "**" (when-let [c (not-empty (get o "Company"))] (str " (" c ")"))
             (when-let [ch (get o "Channel")] (str ", " ch))
             (when-let [nx (not-empty (get o "Next step"))] (str ": " nx))))
      ["Nobody is waiting on you."])
    ["" "## Post"]
    (cond (:posts post) (for [p (:posts post)] (str "- " (link (get p "Post") (get p "Link")) (when-let [d (get p "Date")] (str " (" (subs d 0 10) ")"))))
          (:idea post) [(str "- Nothing planned. An idea from your CV: " (:idea post))]
          :else ["- Nothing planned."])
    (when new-count ["" (str "The morning scan added " new-count " new role" (when (not= 1 new-count) "s") " to the Shortlist.")])
    (when (seq errors) [(str "Sources that failed today: " (str/join "; " errors))]))))

(defn summary
  "The notification's body: one line per section."
  [{:keys [roles replies post]}]
  (str/join "\n"
            [(str "Apply: " (if (seq roles) (str/join ", " (map #(str (get % "Company") " (" (get % "Fit") ")") roles)) "nothing open"))
             (str "Reply: " (if (seq replies) (str/join ", " (map #(get % "Who") replies)) "nobody"))
             (str "Post: " (cond (:posts post) (get (first (:posts post)) "Post") (:idea post) (:idea post) :else "nothing planned"))]))
