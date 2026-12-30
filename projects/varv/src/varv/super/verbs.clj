(ns varv.super.verbs
  "One table for the super-* helpers that call `varv super`: the Router's, in its
  sandbox, and a Worker's, in its REPL. Each entry names the command it sends,
  its positional :args, which become the command's argument keys, the
  trailing :options it allows, given as keywords and values or as one map,
  and the :fixed arguments it always adds. An entry with :map takes one map,
  the command's arguments, instead: with the keys :map allows, or any when it
  is true. This namespace requires nothing, so a
  REPL can load it at start."
  (:require [clojure.string :as str]))

(def ^:private reads
  {'super-threads {:command :threads :map #{:all :limit} :defaults {:all false}
                   :doc "Active (non-archived) threads, or pass {:all true} and/or {:limit n}."}
   'super-routes {:command :routes :map #{:limit}
                  :doc "The latest choices between Gemini Neon and a Claude Worker, oldest first ({:limit n}, default 20): each one's :backend, :source, :why, :signals and :score, then its :outcome, :ticket, :worker and that Worker's state."}
   'super-projects {:command :projects :doc "The repositories Workers start in, by name: {:repo :check :about}."}
   'super-vents {:command :vents :map #{:limit :status}
                 :doc "The latest harness problems Workers and the Router reported with super-vent!, oldest first, each with its :id and :status; {:limit n}, default 20, and {:status \"open\"} for only the open ones."}
   'super-vent! {:command :vent! :args [:text] :options #{:kind :area :signature}
                 :doc "Report a problem with the harness itself, not the task: a held slot, a tool that misbehaves, a rule that got in the way. It goes to a log the person reviews (super-vents) and does not stop you. Optional: :kind (:harness-bug, :flake, :workflow-friction or :infra), :area, a short name such as \"heavy-slot\", and :signature, a key for this very problem such as \"lsp-test/jumpOk\". A report with an open vent's :signature, or its :area and :kind within 2 hours, is added to that vent as a sighting, and that vent is returned."}
   'super-close-vent! {:command :close-vent! :args [:id :status] :options #{:by :of :link :note}
                       :doc "Close vent ID (v12) with STATUS: \"addressed\" with :by what resolved it (\"skill property-tests\", a commit), \"wontfix\", \"duplicate\" with :of the other vent's id, or \"open\" to reopen it or, with a :note, to say why your change leaves it open. :link (a path or URL) and :note are otherwise optional. A Worker's super-done! is refused while its brief cites open vents it has not settled either way."}
   'super-thread {:command :thread :args [:id] :doc "Thread ID with its asks, replies, Workers and follow-ups: a map, or nil for an unknown id. The way to look at one thread rather than listing them all."}
   'super-followups {:command :followups :map #{:thread :state} :defaults {:state :open}
                     :doc "Follow-ups Workers left, oldest first: by default those that wait on the person (proposed, or deferred and due again); {:thread \"T12\"} for one thread's, {:state :all} or :accepted, :deferred, :dismissed."}
   'super-goals {:command :goals :doc "Active and closed Goals with their item strips, NOW/NEXT/LATER waves, and logs."}
   'super-goal {:command :goal :args [:id] :doc "One Goal by id (e.g. \"G4\"): done-when, items, NOW/NEXT/LATER waves, and log."}
   'super-ready {:command :ready :doc "Items ready to start now (all :after dependencies satisfied, not faded), ordered by who is blocked."}
   'super-queue {:command :queue :doc "The unified Queue: :needs-you (by cost of delay), :running, :ready, :done-unread, :goals, :plans, :stewardship, and :calm-line."}
   'super-thread! {:command :thread! :args [:title] :options #{:parent :goal :after} :doc "A new thread titled TITLE (optional :parent, :goal \"G4\", :after [\"T10\"]); returns its id, a bare string such as \"T12\"."}
   'super-start! {:command :start-worker! :args [:thread :brief] :options #{:for :workflow :project :repo :check :bench :repro :replaces :model :backend}
                  :doc "Start a Worker on THREAD with BRIEF. Options: :workflow :project :repo
  :check :bench :repro :for. What you leave out comes from the thread's last
  Worker; :project names one of (super-projects) and brings its repo and
  check, and :repo, a path, is for a new project or one not listed (one that
  does not exist is made as a new jj repository). An archived thread is
  reopened, and a Worker whose session ended is replaced. :for is the id that
  opens the message you act on, such as \"o12\". :replaces, optional, names the
  Worker you expect to replace, refused unless it is the thread's. :model, a
  PROVIDER/MODEL id from policy.edn's :worker-models, runs the Worker on that
  model instead of the default; a replacing Worker keeps the replaced one's.
  The controller sends design work to Gemini Neon, which writes a spec in utkik
  for the person to approve: :workflow :design says the task is one, :bench
  that its result is measured, so it can be optimized, and :backend (:neon or
  :claude) settles it, as :model does. Returns the Worker's id and state, or
  {:backend :neon :ticket}."}})

(def router
  "The Router's verbs. Every one that acts takes a thread id; steer and cancel also take the thread's Worker id."
  (merge reads
         {'super-ask {:command :ask :args [:id] :doc "Ask ID."}
          'super-reply {:command :reply :args [:id] :doc "Reply ID."}
          'super-worker {:command :worker :args [:id] :doc "Worker ID."}
          'super-events {:command :events :map #{:thread :after} :doc "Events {:thread id :after seq}, oldest first."}
          'super-steer! {:command :steer! :args [:thread :text] :options #{:for}
                         :doc "Mail TEXT to THREAD's Worker, resuming it first when its session ended. THREAD may be the Worker's id."}
          'super-cancel! {:command :cancel! :args [:thread :reason] :options #{:for} :doc "Cancel THREAD's Worker, saying REASON. THREAD may be the Worker's id."}
          'super-resume! {:command :pause-ended! :args [:subject] :fixed {:how :now}
                          :doc "Resume now THREAD's Worker that a usage limit paused, which otherwise resumes after the reset. THREAD may be the Worker's id."}
          'super-note! {:command :note! :args [:thread :text] :doc "Set THREAD's summary line."}
          'super-milestone! {:command :milestone! :args [:thread :text] :doc "Mark progress on THREAD worth the person's notice: it shows in the summary line but does not make the thread unread."}
          'super-accept! {:command :accept-followups! :args [:ids] :options #{:for :thread :brief :project :workflow :repo :check :model}
                          :doc "Accept follow-ups IDS (\"f12\" or a vector) as the person asked: one Worker takes them all, on a new thread linked to the first one's (or :thread, an existing one), its brief built from the items, with :brief, the person's words, first. Repo and check come from that thread's last Worker unless :project or :repo name others. Returns {:thread :id :state}."}
          'super-defer! {:command :triage-followups! :args [:ids] :options #{:until :after :for} :fixed {:to :deferred}
                         :doc "Defer follow-ups IDS until a date (:until \"2026-12-20\") or until thread :after's Worker finishes (:after \"T12\"); then they wait on the person again."}
          'super-dismiss! {:command :triage-followups! :args [:ids :reason] :options #{:for} :fixed {:to :dismissed}
                           :doc "Dismiss follow-ups IDS, saying REASON, which is kept so the item is not suggested again."}
          'super-file-followup! {:command :file-followup! :map #{:thread :title :why :brief :severity :evidence :goal :after :project :workflow}
                                 :doc "File an item/follow-up (optionally under :goal \"G4\", with :after [...], or on :thread), as when filing a capture or leftover."}
          'super-goal! {:command :goal! :args [:title] :options #{:done-when :for}
                        :doc "Create a new Goal with one-line TITLE and optional :done-when outcome statement. Returns its id (e.g. \"G4\")."}
          'super-update-goal! {:command :update-goal! :args [:id] :options #{:title :done-when :for}
                               :doc "Update Goal ID's :title and/or :done-when."}
          'super-close-goal! {:command :close-goal! :args [:id] :options #{:reason :for}
                              :doc "Close Goal ID with optional :reason."}
          'super-reopen-goal! {:command :reopen-goal! :args [:id] :options #{:for}
                               :doc "Reopen closed Goal ID."}
          'super-plan-goal! {:command :plan-goal! :map #{:goal :title :done-when :items :for}
                             :doc "Propose a Goal plan (new or existing :goal, :title, :done-when, :items [{:ref \"I1\" :title :brief :why :after [\"I2\"] :project :workflow :severity}]) as one proposal the person accepts or edits. Never starts Workers directly."}
          'super-link-after! {:command :link-after! :args [:item :after] :options #{:for}
                              :doc "Set ITEM's :after dependencies (e.g. [\"T10\" \"f3\"]; acyclic)."}
          'super-assign-goal! {:command :assign-goal! :args [:item :goal] :options #{:for}
                               :doc "Attach ITEM (thread or follow-up) to GOAL (\"G4\"), or nil for Loose."}}))

(def worker
  "A Worker's verbs. It acts on its own thread and itself, which its token names."
  (merge reads
         {'super-ask! {:command :ask! :map true
                       :doc "File ASK ({:kind :text :options :recommended :details :evidence :stopped :supersedes :revision}) and return its id. :text is one line; :details and the :evidence file hold the rest."}
          'super-answered! {:command :answered! :args [:reply] :doc "Record that reply ID has been acted on."}
          'super-note! {:command :note! :args [:text] :doc "Set the thread's summary line."}
          'super-budget! {:command :override-budget! :map #{:extra-tokens :usd-cap}
                          :doc "Raise the thread's spend threshold after a [Budget] warning ({:extra-tokens 5000000 :usd-cap 0}; :usd-cap is the API dollars that may go with it). Where policy.edn gates :budget.override, this waits while the person approves on the laptop or phone, and throws when they do not; without the gate only the person may."}
          'super-milestone! {:command :milestone! :args [:text] :doc "Mark progress worth the person's notice: it shows in the summary line but does not make the thread unread."}
          'super-followup! {:command :file-followup! :map #{:title :why :brief :severity :evidence :goal :after}
                            :doc "File a follow-up the person triages: work you leave that a Worker could take ({:title \"one line\" :why \"why it matters\" :brief \"what to do\" :severity :low|:medium|:high :evidence \"/abs\" :goal \"G4\" :after [\"T12\"]}). Returns its id."}
          'super-done! {:command :finish-worker! :options #{:onto :followups} :fixed {:state-after :done}
                        :doc "End this Worker as done. :followups is required: a vector of follow-ups
  ({:title :why :brief :severity}, as super-followup! takes) for what is left,
  or [] when nothing is. The controller first rebases its revision onto the
  tip of the line; :onto commit-id names the tip when the line has two.
  When the rebase leaves conflicts it returns {:conflicts :todo} instead and
  the Worker keeps running: resolve them, then call it again. In a repository
  with a merge check it returns {:landing :queued :todo}: the landing waits for
  that check, whose pass finishes the Worker. End the turn and leave the
  workspace as it is; a conflict or a failed check comes back as mail, and only
  then call it again."}
          'super-failed! {:command :finish-worker! :args [:reason] :options #{:followups} :fixed {:state-after :failed}
                          :doc "End this Worker as failed, saying REASON; :followups as for super-done! is required."}}))

(defn- refuse [sym message]
  (throw (ex-info (str "varv super: " sym " " message) {:error :invalid})))

(defn- checked
  [sym opts allowed]
  (when-let [bad (seq (remove allowed (keys opts)))]
    (refuse sym (str "has no option " (pr-str (first bad)) "; allowed: " (str/join " " (sort allowed)))))
  opts)

(defn usage
  "How to call SYM, as a list: (super-steer! thread text & {:for})."
  [sym {:keys [args options map]}]
  (str "(" (str/join " " (concat [sym] (cond (set? map) [(str "{" (str/join " " (sort map)) "}")] map ["{...}"] :else (clojure.core/map name args))
                                    (when options [(str "& {" (str/join " " (sort options)) "}")])))
       ")"))

(defn verb
  "The function for SYM's entry SPEC, which sends its command through CALL!
  (command args) and returns what that returns."
  [call! sym {:keys [command args options map fixed defaults] :as spec}]
  (fn [& xs]
    (if map
      (let [[m & more] xs]
        (when (or more (not (or (nil? m) (map? m)))) (refuse sym (str "takes one map: " (usage sym spec))))
        (call! command (merge defaults (if (set? map) (checked sym m map) m) fixed)))
      (let [[pos more] (split-at (count args) xs)
            opts (cond (empty? more) {}
                       (and (= 1 (count more)) (or (nil? (first more)) (map? (first more)))) (first more)
                       (even? (count more)) (apply hash-map more)
                       :else (refuse sym (str "takes " (usage sym spec))))]
        (when (< (count pos) (count args)) (refuse sym (str "takes " (usage sym spec))))
        (when (and (seq opts) (empty? options)) (refuse sym (str "takes no options: " (usage sym spec))))
        (call! command (merge (checked sym opts (or options #{})) (zipmap args pos) fixed))))))

(defn bind
  "{sym fn} for every verb in TABLE, each sending through CALL!."
  [call! table]
  (into {} (for [[sym spec] table] [sym (verb call! sym spec)])))
