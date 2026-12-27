(ns utkik.exec-assign-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [utkik.agy-conn-test :as act]
            [utkik.conn.agy :as agy]
            [utkik.server :as server]))

(defn- temp-dir [prefix] (str (fs/create-temp-dir {:prefix prefix})))

(defn- u [ctx command args]
  (server/handle ctx {:token (:token ctx) :command command :args args}))

(defn- fake-varv-host [log]
  (let [n (atom 0)]
    (fn [command args & _]
      (when-not (#{:sections :cursor :wait :events} command)
        (swap! log conj [command args]))
      (case command
        :sections {:ok {:sections [] :backlog []}}
        :cursor {:ok 0}
        :wait {:error :unknown-command}
        :events {:ok []}
        :thread! {:ok (str "T" (swap! n inc))}
        :start-worker! (if (or (:project args) (:repo args))
                         {:ok {:worker (str "W" @n) :thread (:thread args)}}
                         {:error :invalid :field :repo :message "start-worker! needs :project or :repo"})
        {:ok true}))))

(deftest end-to-end-neon-to-opus-and-obs-promotion
  (let [dir (temp-dir "utkik-p2")
        fake-acp (temp-dir "utkik-p2-acp")
        spec-dir (str (fs/path dir "guix-docs"))
        _ (fs/create-dirs spec-dir)
        varv-log (atom [])
        ctx (server/start! {:dir dir
                            :connectors [:agy :varv :local]
                            :connectors? true
                            :connector-opts {:agy (merge (act/fake-acp-opts fake-acp)
                                                         {:brain-dir (temp-dir "utkik-p2-brain")
                                                          :background false})
                                             :varv {:call (fake-varv-host varv-log) :poll-ms 60000}}
                            :policy {:spec-dir spec-dir :neon-model "gemini-4-neon"}
                            :jev-classify (fn [_ & _] {:available false :says-small false :confident false})})]
    (try
      (testing "1. Big design trigger dispatches Gemini Neon over real ACP stdio"
        (let [r (:ok (u ctx :ingest! {:id "p2-1" :source :tern :project "utkik" :text "Design unified control plane"}))
              uid (:ticket r)]
          (is (= :big-design (:tier r)))
          (is (= :designing (:phase (:ok (u ctx :ticket {:id uid})))))
          (let [th (:ok (u ctx :thread {:id (str "ticket:" uid)}))
                sid (get-in th [:jump :conversation])]
            (is (= :agy (get-in th [:jump :kind])))
            (is (string? sid))
            (is (= :not-found (:error (u ctx :thread {:id (str "agy:" sid)})))
                "assign-neon! must not create a duplicate agy:<sid> thread")
            (agy/poll-once! (agy/handle-of (:conn-ctx ctx)))
            (is (= :not-found (:error (u ctx :thread {:id (str "agy:" sid)})))
                "poll-once! must not create a duplicate agy:<sid> thread for a ticket-owned session")
            ;; Legacy duplicate agy:<sid> is quietly archived on poll-once!
            (u ctx :upsert-thread! {:id (str "agy:" sid) :handle (subs sid 0 (min 8 (count sid))) :title "Legacy dup"})
            (agy/poll-once! (agy/handle-of (:conn-ctx ctx)))
            (is (some? (:archived-at (:ok (u ctx :thread {:id (str "agy:" sid)}))))
                "poll-once! quietly archives legacy agy:<sid> duplicates owned by a ticket")
            ;; Owner note on ticket:U<n> routes through :agy to the Neon session
            (let [prompts-before (count (filter #(= "session/prompt" (:method %)) (act/fake-log fake-acp)))]
              (is (:ok (u ctx :note! {:thread uid :text "Please also cover rollback"})))
              (is (> (count (filter #(= "session/prompt" (:method %)) (act/fake-log fake-acp))) prompts-before)
                  "owner note on Neon ticket dispatches to agy session")))
          (let [log (act/fake-log fake-acp)]
            (is (some #(= "session/new" (:method %)) log))
            (is (some #(and (= "session/set_config_option" (:method %))
                            (= "gemini-4-neon" (get-in % [:params :value])))
                      log))
            (is (some #(and (= "session/new" (:method %))
                            (str/includes? (str (get-in % [:params :_meta :antigravity :systemPrompt :append])) "utkik propose-plan"))
                      log)))

          (testing "2. Neon submits spec in guix/docs -> owner approves -> Opus child workers start in varv"
            (let [spec (str (fs/path spec-dir "u1-control-plane-design.html"))
                  prop (:ok (u ctx :propose-plan! {:ticket uid :spec-path spec :spec-body "<html>spec</html>"
                                                   :summary "Control plane architecture"
                                                   :children [{:title "Malm kernel" :project "utkik" :brief "Add Z3 rules"}
                                                              {:title "Outbox" :project "utkik" :brief "Add SQLite outbox"}]}))
                  sha (:spec-sha prop)
                  app (:ok (u ctx :approve! {:thread uid}))]
              (is (= :implementing (:phase app)))
              (is (= 2 (count (:children app))))
              (let [starts (filter #(= :start-worker! (first %)) @varv-log)]
                (is (= 2 (count starts)))
                (is (every? #(str/includes? (:brief (second %)) (subs sha 0 12)) starts))
                (is (every? #(str/includes? (:brief (second %)) (str "utkik escalate " uid)) starts)))
              (let [child-th (:ok (u ctx :thread {:id (str "ticket:" (first (:children app)))}))]
                (is (= :varv-thread (get-in child-th [:jump :kind])))
                (is (str/starts-with? (get-in child-th [:jump :thread]) "T")))

              (testing "3. Opus escalates design gap -> dispatches back to Gemini Neon ACP"
                (let [prompts-before (count (filter #(= "session/prompt" (:method %)) (act/fake-log fake-acp)))
                      esc (:ok (u ctx :escalate-design! {:ticket uid :reason "Outbox schema clashes with legacy v1"}))]
                  (is (= :designing (:phase esc)))
                  (let [prompts-after (filter #(= "session/prompt" (:method %)) (act/fake-log fake-acp))]
                    (is (> (count prompts-after) prompts-before))
                    (is (str/includes? (get-in (last prompts-after) [:params :prompt 0 :text])
                                       "Outbox schema clashes with legacy v1")))))))))

      (testing "4. Observed obs anomaly -> owner accepts triage card -> starts varv investigation worker"
        (let [starts-before (count (filter #(= :start-worker! (first %)) @varv-log))
              obs (:ok (u ctx :ingest! {:id "obs-e2e" :source :obs :actor :obs :kind :inferred
                                        :severity :high :signature "crash:pipewire"
                                        :title "pipewire crashed 5 times"
                                        :text "auto-triage: pipewire crashed"
                                        :evidence "/tmp/pw.txt" :fix "restart pipewire"}))]
          (is (= :observe-only (:verdict obs)))
          (let [acc (:ok (u ctx :triage! {:thread "obs:crash:pipewire" :decision :accept}))]
            (is (some? (:ticket acc)))
            (let [starts-after (filter #(= :start-worker! (first %)) @varv-log)
                  last-start (second (last starts-after))]
              (is (= (inc starts-before) (count starts-after)))
              (is (= :investigation (:workflow last-start)))
              (is (= "guix" (:project last-start)))
              (is (str/includes? (:brief last-start) "/tmp/pw.txt"))))))

      (testing "5. Popup screenshot ingest passes attachments to both Neon ACP and Opus Worker"
        (let [shot (str (fs/path dir "popup-shot.png"))
              _ (fs/write-bytes shot (byte-array [(unchecked-byte 0x89) 0x50 0x4e 0x47 0x0d 0x0a 0x1a 0x0a]))
              neon-res (:ok (u ctx :ingest! {:id "popup-neon" :source :popup :actor :owner :kind :explicit
                                             :project "utkik" :text "" :attachments [shot]}))
              prompts (filter #(= "session/prompt" (:method %)) (act/fake-log fake-acp))
              last-blocks (get-in (last prompts) [:params :prompt])]
          (is (= :admit-explicit (:verdict neon-res)))
          (is (some? (:ticket neon-res)))
          (is (= 2 (count last-blocks)) "Neon receives text block plus attached screenshot")
          (let [opus-res (:ok (u ctx :ingest! {:id "popup-opus" :source :popup :actor :owner :kind :explicit
                                               :text "#small Fix mouse glitch" :attachments [shot]}))
                last-start (second (last (filter #(= :start-worker! (first %)) @varv-log)))]
            (is (= :admit-explicit (:verdict opus-res)))
            (is (= "guix" (:project last-start)) "untargeted popup small-project defaults to guix so varv start-worker! succeeds")
            (is (str/includes? (:brief last-start) (str "[Image from the utkik: " shot ". "))))
          (let [segel-res (:ok (u ctx :ingest! {:id "popup-segel" :source :popup :actor :owner :kind :explicit
                                                :text "#small Fix cursor glitch in segel"}))
                last-start (second (last (filter #(= :start-worker! (first %)) @varv-log)))]
            (is (= :admit-explicit (:verdict segel-res)))
            (is (= "segel" (:project last-start)) "popup mentioning segel infers project segel"))))

      (finally
        (server/stop! ctx)
        (fs/delete-tree dir)
        (fs/delete-tree fake-acp)))))

(deftest one-ticket-carries-its-work-from-neon-to-opus-and-back
  (let [dir (temp-dir "utkik-one")
        fake-acp (temp-dir "utkik-one-acp")
        spec-dir (str (fs/path dir "guix-docs"))
        varv-log (atom [])
        ctx (server/start! {:dir dir
                            :connectors [:agy :varv :local]
                            :connectors? true
                            :connector-opts {:agy (merge (act/fake-acp-opts fake-acp)
                                                         {:brain-dir (temp-dir "utkik-one-brain") :background false :debounce-ms 0})
                                             :varv {:call (fake-varv-host varv-log) :poll-ms 60000}}
                            :policy {:spec-dir spec-dir}
                            :jev-classify (fn [_ & _] {:available false :says-small false :confident false})})
        h (agy/handle-of (:conn-ctx ctx))
        thread (fn [id] (:ok (u ctx :thread {:id id})))
        tid "ticket:U1"
        shown #(select-keys (thread tid) [:preview :final :final-from :work-state])
        live-text #(str (get-in @(:state h) [:attached % :acc :text]))
        propose! (fn [n]
                   (is (:ok (u ctx :propose-plan! {:ticket "U1" :spec-path (str (fs/path spec-dir (str "u1-v" n ".html")))
                                                   :spec-body (str "<html>v" n "</html>") :summary (str "Plan " n)})))
                   (:ok (u ctx :approve! {:thread tid})))
        cancel! (fn [sid]
                  (agy/dispatch (:conn-ctx ctx) {:action :cancel :thread (str "agy:" sid)})
                  (is (act/await! (:state h) 10000 #(nil? (get-in @(:state h) [:attached sid :turn])))))
        ends-unseen! (fn [sid]
                       (let [before (shown)]
                         (agy/dispatch (:conn-ctx ctx) {:action :note :thread (str "agy:" sid) :text "late words"})
                         (is (act/await! (:state h) 10000 #(str/includes? (live-text sid) "late words")))
                         (is (= before (shown)))
                         (cancel! sid)
                         (is (= before (shown)))))
        one-thread! (fn [sids]
                      (agy/poll-once! h)
                      (is (= ["U1"] (map :id (:ok (u ctx :tickets {})))) "no U1.1")
                      (doseq [id (concat ["ticket:U1.1"] (map #(str "agy:" %) sids) ["varv:T1" "varv:T2"])]
                        (is (nil? (thread id)) (str id " duplicates U1"))))]
    (fs/create-dirs spec-dir)
    (try
      (is (= "U1" (:ticket (:ok (u ctx :ingest! {:id "one" :source :tern :project "utkik" :text "Design the HOLD queue"})))))
      (let [neon (get-in (thread tid) [:jump :conversation])]
        (is (= [:agy true] [(get-in (thread tid) [:jump :kind]) (string? neon)]))
        (is (act/await! (:state h) 10000 #(get-in @(:state h) [:attached neon :turn])))
        (testing "approving a design without parts starts Opus on the same ticket"
          (let [approved (propose! 1)]
            (is (= [:implementing []] ((juxt :phase :children) approved))))
          (is (= {:kind :varv-thread :thread "T1"} (select-keys (:jump (thread tid)) [:kind :thread])))
          (one-thread! [neon]))
        (testing "Neon's turn, still streaming, no longer shows on the ticket"
          (ends-unseen! neon)
          (is (= :implementing (:phase (:ok (u ctx :ticket {:id "U1"}))))))
        (testing "an escalation hands the ticket back to Neon, and a revised design on to a new Opus worker"
          (is (:ok (u ctx :escalate-design! {:ticket "U1" :reason "HOLD on, a gap"})))
          (is (= :agy (get-in (thread tid) [:jump :kind])))
          (let [again (get-in (thread tid) [:jump :conversation])]
            (cancel! again)
            (agy/dispatch (:conn-ctx ctx) {:action :open :thread (str "agy:" again)})
            (is (:ok (u ctx :note! {:thread tid :text "HOLD that thought"})) "the note loads Neon's closed session again")
            (propose! 2)
            (is (= {:kind :varv-thread :thread "T2"} (select-keys (:jump (thread tid)) [:kind :thread])))
            (ends-unseen! again)
            (one-thread! [neon again]))
          (let [aid (:active-assignment (:ok (u ctx :ticket {:id "U1"})))]
            (is (:ok (u ctx :assignment-ended! {:assignment aid :outcome :done :summary "Built"})))
            (is (:ok (u ctx :pass-verify! {:ticket "U1"})))
            (is (= {:work-state :done :final "Built" :final-from "varv"} (select-keys (shown) [:work-state :final :final-from]))))))
      (finally
        (server/stop! ctx)
        (fs/delete-tree dir)
        (fs/delete-tree fake-acp)))))
