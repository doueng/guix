;; Semantic --view projection for verify/quint/workflow.qnt.
;; Use with: snabb verify:quint serial --view verify/quint/workflow_view.clj --chart /tmp/workflow.mmd
{:title "varv wf lifecycle"
 :state (fn [{:keys [status phase landing landed]}]
          (cond
            landed (str "Landed (" (name status) ")")
            landing (str "Queued to land (" (name status) ")")
            (= :Active status) (str "Active: " (name phase))
            :else (name status)))
 :step (fn [from to]
         (cond
           (and (not (:landed from)) (:landed to)) "lands on trunk"
           (and (not (:landing from)) (:landing to)) "queues merge-train landing"
           (and (:landing from) (not (:landing to)) (not (:landed to))) "landing fails, stays open"
           (and (= :Active (:status from)) (= :Done (:status to))) "final gate passes"
           (and (= :Active (:status from)) (= :Blocked (:status to))) "exceeds visit cap"
           (and (not= :Abandoned (:status from)) (= :Abandoned (:status to))) "run abandoned"
           (not= (:phase from) (:phase to)) (str "moves to " (name (:phase to)))
           :else nil))
 :group (fn [{:keys [status landed]}]
          (cond
            landed "landed"
            (= :Blocked status) "blocked"
            (= :Abandoned status) "abandoned"
            (= :Done status) "done"
            :else "active"))
 :colors {"active"    "fill:#e6f4f5,stroke:#0d7680"
          "done"      "fill:#e6f4ea,stroke:#137333"
          "landed"    "fill:#d2e3fc,stroke:#1a73e8"
          "blocked"   "fill:#fce8e6,stroke:#990f3d"
          "abandoned" "fill:#f1f3f4,stroke:#5f6368"}}
