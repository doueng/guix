(ns varv.vents-property-test
  "A Worker that lands a fix settles the vents its brief cites, over a real
  controller and wire commands. The generator keeps which vents each brief
  names, so the expected refusal never comes from reading the brief back.
  And a storm of reports of one problem is one vent, against a small model."
  (:require [varv.hermetic :as hermetic]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest use-fixtures]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [varv.props :as props]
            [varv.super :as super]
            [varv.super.client :as client]
            [varv.super.vents :as vents]))

(use-fixtures :once hermetic/fixture)

(def ^:private noise
  "Text that looks like a vent and names none."
  ["API v1.2" "rev3" "v2x" "SGTG_v4" "v" "T5" "lib-v1" "1.v3" ""])

(def ^:private gen-piece
  "[text ids]: a piece of a brief and the vent numbers it names."
  (let [n (gen/frequency [[8 (gen/choose 1 6)] [1 (gen/elements [0 7 99 999999999])]])]
    (gen/frequency
     [[4 (gen/let [a n form (gen/elements ["v%d" "(v%d)" "vent v%d." "v%d," "\nv%d:"])] [(format form a) #{a}])]
      [2 (gen/let [a (gen/choose 1 6) len (gen/choose 0 4) sep (gen/elements ["-" "–" " - " " to " " through "])]
           [(str "v" a sep "v" (+ a len)) (set (range a (+ a len 1)))])]
      [2 (gen/fmap (fn [s] [s #{}]) (gen/elements noise))]])))

(def ^:private gen-any-case
  (gen/let [workflow (gen/frequency [[6 (gen/elements [:change :bug-fix :quick])] [1 (gen/return :investigation)]])
            pieces (gen/vector gen-piece 0 5)
            ;; What happened to each vent before the Worker started, and what it does before finishing.
            before (gen/vector (gen/elements [:open :open :open :closed :noted-by-owner]) 0 6)
            acts (gen/vector (gen/elements [:none :none :addressed :noted :reopened]) 6)]
    {:workflow workflow :pieces pieces :before before :acts acts}))

(def ^:private gen-uniform-case
  "A Worker whose brief cites its first two vents, both open, and which treats
  every vent alike."
  (gen/let [any gen-any-case
            fix (gen/elements [:change :bug-fix :quick])
            [workflow act] (gen/elements [[fix :addressed] [fix :noted] [fix :none] [:investigation :none]])]
    (-> (assoc any :workflow workflow :acts (vec (repeat 6 act)))
        (update :pieces #(into [["v1-v2" #{1 2}]] %))
        (update :before #(into [:open :open] (take 4) %)))))

(def ^:private gen-case (gen/frequency [[1 gen-any-case] [1 gen-uniform-case]]))

(defn- expected
  "The vents that must refuse INPUT's finish, as :want, and the :reached labels."
  [{:keys [workflow pieces before acts]}]
  (let [fix? (not= :investigation workflow)
        cited (set (mapcat second pieces))
        named (filter #(cited (inc %)) (range (count before)))
        open? (fn [i] (case (nth acts i)
                        (:addressed :noted) false
                        :reopened true
                        (not= :closed (nth before i))))
        want (if fix? (mapv #(str "v" (inc %)) (filter open? named)) [])
        landed-with (fn [act] (and fix? (empty? want) (some #(= act (nth acts %)) named)))]
    {:want want
     :reached (cond-> #{}
                (and (not fix?) (some open? named)) (conj :investigation-landed-with-open-vents)
                (seq want) (conj :refused)
                (next want) (conj :several-refused)
                (landed-with :noted) (conj :landed-with-a-noted-vent)
                (landed-with :addressed) (conj :landed-with-a-closed-vent))}))

(defn- problems
  "What broke when the Worker of INPUT finished on the controller at DIR, whose
  opened Workers' tokens are in OPENED, as [[what ...]]."
  [{:keys [dir opened]} {:keys [workflow pieces before acts] :as input}]
  (doseq [f [(vents/log-file dir) (vents/status-file dir)]] (fs/delete-if-exists f))
  (let [call #(client/call! dir %)
        ok! #(let [r (call %)] (if (contains? r :ok) (:ok r) (throw (ex-info "refused" r))))
        id #(str "v" (inc %))
        close! (fn [token i how]
                 (when-let [args (case how
                                   (:closed :addressed) {:status "addressed" :by "T1 change"}
                                   (:noted :noted-by-owner) {:status "open" :note "needs new hardware"}
                                   :reopened {:status "open"}
                                   nil)]
                   (ok! (cond-> {:command :close-vent! :args (assoc args :id (id i))} token (assoc :token token)))))
        _ (doseq [[i how] (map-indexed vector before)]
            (ok! {:command :vent! :args {:text "slot held"}})
            (close! nil i how))
        thread (ok! {:command :thread! :args {:title "fix"}})
        w (:id (ok! {:command :start-worker!
                     :args {:thread thread :workflow workflow :repo (str (fs/home)) :check "true" :repro "false"
                            :brief (str "Fix this. " (str/join " " (map first pieces)))}}))
        _ (hermetic/wait-for #(get @opened w))
        token (get @opened w)
        finish #(call {:token token :command :finish-worker! :args {:state-after % :followups [] :reason "r"}})
        _ (doseq [[i act] (map-indexed vector (take (count before) acts))] (close! token i act))
        {:keys [want reached]} (expected input)
        r (finish :done)]
    (run! props/reached! reached)
    (cond
      (empty? want) (when (not= {:ok w} r) [[:refused-though-settled r]])
      (contains? r :ok) [[:landed-unsettled want]]
      :else
      (concat (when (not= [:vents-open want] [(keyword (:error r)) (vec (:vents (:data r)))]) [[:want want :got r]])
              (when (not= :working (keyword (:state (ok! {:command :worker :args {:id w}})))) [[:refusal-ended-the-worker]])
              (do (doseq [v want] (ok! {:token token :command :close-vent! :args {:id v :status "addressed" :by "T1 change"}}))
                  (when (not= {:ok w} (finish :done)) [[:refused-after-closing]]))))))

(deftest property-a-fix-lands-only-once-the-vents-its-brief-cites-are-settled
  (let [dir (str (fs/create-temp-dir {:prefix "varv-vents"}))
        ws (str (fs/create-temp-dir {:prefix "varv-vents-ws"}))
        opened (atom {})
        c (super/start! {:dir dir :conversations (str (fs/create-temp-dir {:prefix "varv-vents-conv"})) :scan-ms 10
                         :launch {:workspace! (fn [_ w] (str (fs/create-dirs (fs/path ws (str (:thread w) "-" (:generation w))))))
                                  :open! (fn [{:keys [conversation token]}]
                                           (swap! opened assoc (str/replace conversation "super-" "") token)
                                           (str "buf-" conversation))
                                  :land! (constantly {:landed nil}) :retire! (constantly nil) :release! (constantly nil)
                                  :wf-status (constantly :done)}})]
    (try
      (props/check "settle cited vents" 60
                   (prop/for-all [input gen-case] (empty? (problems {:dir dir :opened opened} input)))
                   :explain #(problems {:dir dir :opened opened} %)
                   :reach #{:refused :several-refused :investigation-landed-with-open-vents
                            :landed-with-a-noted-vent :landed-with-a-closed-vent})
      (finally (super/stop! c)))))

(def ^:private two-hours 7200000)

(def ^:private gen-tape
  "Reports, closings and reopenings with the clock between them. A case draws its
  labels from small pools, so repeats are common, and each spelling varies."
  (gen/let [weights (gen/vector (gen/choose 1 8) 3)
            unlabelled (gen/choose 1 4)
            n (gen/frequency [[1 (gen/choose 0 6)] [3 (gen/choose 7 40)]])]
    (let [maybe-nil #(gen/frequency [[unlabelled (gen/return nil)] [4 %]])
          report (gen/let [gap (gen/frequency [[3 (gen/elements [0 1 60000])]
                                               [2 (gen/elements [(dec two-hours) two-hours (inc two-hours)])]
                                               [1 (gen/choose 0 100000000)]])
                           kind (maybe-nil (gen/elements ["harness-bug" "flake" "workflow-friction" "infra"]))
                           area (maybe-nil (gen/elements ["heavy-slot" "é"]))
                           signature (maybe-nil (gen/elements ["a" "b/c"]))
                           spelling (gen/elements [:plain :keyword :upper :padded])]
                   [:report {:gap gap :kind kind :area area :signature signature :spelling spelling}])
          pick (fn [op] (gen/fmap #(vector op %) (gen/choose 0 40)))
          any (gen/vector (gen/frequency (mapv vector weights [report (pick :close) (pick :reopen)])) n)
          ;; An outage many Workers report by area alone, about as far apart as the window is long.
          outage (gen/fmap (fn [gaps] (mapv #(vector :report {:gap % :kind "infra" :area "heavy-slot" :signature nil :spelling :plain}) gaps))
                           (gen/vector (gen/elements [1 (dec two-hours) two-hours two-hours (inc two-hours)]) 2 6))]
      (gen/one-of [any (gen/fmap #(apply into %) (gen/tuple outage any))]))))

(defn- spell [how s]
  (case how :plain s :keyword (keyword s) :upper (str/upper-case s) :padded (str " " s "\n")))

(defn- repeats?
  "The promise: whether report R at NOW is of the problem of model vent V."
  [{:keys [kind area signature]} now v]
  (and (:open? v)
       (or (and signature (= signature (:signature v)))
           (and kind area (= kind (:kind v)) (= area (:area v))
                (not (and signature (:signature v)))
                (<= (- now (peek (:seen v))) two-hours)))))

(defn- storm-problem
  "Play TAPE on a vents log and on a vector of vents, and return the first step
  after which they differ, or nil."
  [tape]
  (let [dir (str (fs/create-temp-dir {:prefix "varv-vents-storm"}))
        base 1766577600000
        at #(str (java.time.Instant/ofEpochMilli (+ base %)))
        shown (fn [vs] (mapv (fn [v] [(:id v) (= "open" (:status v)) (:kind v) (:area v) (:signature v) (:text v)
                                      (or (:count v) 1) (mapv (juxt :at :from :text) (:sightings v))])
                             vs))
        expected (fn [m] (vec (map-indexed (fn [i {:keys [open? kind area signature seen]}]
                                             [(str "v" (inc i)) open? kind area signature (str "seen at " (first seen)) (count seen)
                                              (mapv (fn [t] [(at t) "W1" (str "seen at " t)]) (rest seen))])
                                           m)))]
    (try
      (loop [[[op arg :as step] & more] tape now 0 m []]
        (if-not step
          nil
          (let [[now m returned]
                (case op
                  :report
                  (let [{:keys [gap spelling]} arg
                        now (+ now gap)
                        ;; A signature match wins over an area's, and the newest vent over older ones.
                        rank (fn [i] [(if (and (:signature arg) (= (:signature arg) (:signature (nth m i)))) 1 0) i])
                        hit (last (sort-by rank (filter #(repeats? arg now (nth m %)) (range (count m)))))
                        labels (into {} (for [k [:kind :area :signature] :when (get arg k)] [k (spell spelling (get arg k))]))
                        vent (vents/append! dir (merge {:at (at now) :from "W1"} (vents/report (assoc labels :text (str " seen at " now "\n")))))]
                    (props/reached! :joined-by-signature (and hit (pos? (first (rank hit)))))
                    (props/reached! :joined-by-area (and hit (zero? (first (rank hit)))))
                    (props/reached! :joined-at-the-last-moment (and hit (zero? (first (rank hit))) (= two-hours gap)))
                    (props/reached! :a-storm-longer-than-its-window
                                    (and hit (zero? (first (rank hit))) (> (- now (first (:seen (nth m hit)))) two-hours)))
                    (props/reached! :same-area-too-late
                                    (and (nil? hit) (some #(and (:open? %) (:kind arg) (:area arg) (= (:kind arg) (:kind %)) (= (:area arg) (:area %))) m)))
                    (props/reached! :closed-problem-came-back
                                    (and (nil? hit) (:signature arg) (some #(= (:signature arg) (:signature %)) m)))
                    (props/reached! :unlabelled (not-any? arg [:kind :area :signature]))
                    [now
                     (if hit
                       (update-in m [hit :seen] conj now)
                       (conj m (assoc (select-keys arg [:kind :area :signature]) :open? true :seen [now])))
                     [(:id vent) (str "v" (inc (or hit (count m))))]])
                  (:close :reopen)
                  (if (empty? m)
                    [now m nil]
                    (let [i (mod arg (count m))]
                      (vents/close! dir "W2" (merge {:id (str "v" (inc i))} (if (= :close op) {:status "addressed" :by "T1"} {:status "open"})))
                      (props/reached! :reopened-after-sightings (and (= :reopen op) (not (:open? (nth m i))) (next (:seen (nth m i)))))
                      [now (assoc-in m [i :open?] (= :reopen op)) nil])))
                want (expected m)
                got (shown (vents/all dir))]
            (cond (not= want got) {:step step :want want :got got}
                  (not= (first returned) (second returned)) {:step step :returned returned}
                  :else (recur more now m)))))
      (finally (fs/delete-tree dir)))))

(deftest property-reports-of-one-problem-are-one-vent
  (props/check "vent storms" 200
               (prop/for-all [tape gen-tape] (nil? (storm-problem tape)))
               :explain storm-problem
               :reach #{:joined-by-signature :joined-by-area :joined-at-the-last-moment :a-storm-longer-than-its-window
                        :same-area-too-late :closed-problem-came-back :unlabelled :reopened-after-sightings}))
