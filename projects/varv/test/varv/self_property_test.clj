(ns varv.self-property-test
  "Property-based tests (with reach claims) and thin real-boundary integration
  for varv.self live mutation, exact out-of-order undo, structural rewrite-clj
  patching, real clean-process snabb probes, and varv.self-metrics scorecards."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [varv.hermetic :as hermetic]
            [varv.props :as props]
            [varv.self :as self]
            [varv.self-metrics :as self-metrics]
            [varv.super.skill-review :as skill-review]))

(use-fixtures :once hermetic/fixture)

(defn- tmp [prefix] (str (fs/create-temp-dir {:prefix prefix})))

(defn- ex-err [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:error (ex-data e)))))

;; --- Property 1: Live mutation stack & out-of-order discard vs reference model ---

(def ^:private gen-live-ops
  (gen/vector
   (gen/frequency
    [[3 (gen/let [sym (gen/elements ['a 'b 'c])
                  v (gen/choose 10 99)]
          [:define-var sym v])]
     [2 (gen/let [sym (gen/elements ['n1 'n2])
                  v (gen/choose 100 199)]
          [:define-var sym v])]
     [1 (gen/let [sym (gen/elements ['a 'n1])]
          [:define-throwing sym])]
     [2 (gen/let [dv (gen/elements [:k1 :k2 :k3])
                  v (gen/choose 200 299)]
          [:define-method dv v])]
     [2 (gen/let [pass? gen/boolean]
          [:exercise pass?])]
     [2 (gen/return [:discard-latest])]
     [2 (gen/let [idx (gen/choose 0 5)]
          [:discard-idx idx])]
     [1 (gen/return [:discard-all])]])
   6 28))

(def ^:private pbt-sandbox-ns 'varv.self-pbt-sandbox)

(defn- eval-live-trace
  [ops]
  (let [ns-sym pbt-sandbox-ns
        log-dir (tmp "self-pbt-log")
        log-path (str (fs/path log-dir "events.jsonl"))]
    (let [ns-obj (create-ns ns-sym)]
      (doseq [s (keys (ns-interns ns-obj))]
        (ns-unmap ns-obj s)))
    (try
      (binding [*ns* (find-ns ns-sym)]
        (eval '(clojure.core/refer-clojure))
        (eval '(defn a "doc-a" [] 1))
        (eval '(defn b "doc-b" [] 2))
        (eval '(def c 3))
        (eval '(defmulti mm :k))
        (eval '(defmethod mm :k1 [_] 101)))
      (self/reset-session! {:log-path log-path})
      (let [base-vars {'a {:val 1 :doc "doc-a" :fn? true}
                       'b {:val 2 :doc "doc-b" :fn? true}
                       'c {:val 3 :doc nil :fn? false}}
            base-methods {:k1 101}
            read-live (fn []
                        (let [ns-obj (find-ns ns-sym)
                              interns (ns-interns ns-obj)]
                          {:vars (into {} (for [s ['a 'b 'c 'n1 'n2]
                                                :let [v (get interns s)]
                                                :when v]
                                            [s {:val (if (fn? @v) (@v) @v)
                                                :doc (:doc (meta v))}]))
                           :methods (let [mf @(get interns 'mm)]
                                      (into {} (for [k [:k1 :k2 :k3]
                                                     :when (contains? (methods mf) k)]
                                                 [k (mf {:k k})])))}))
            expected (fn [active]
                       (let [vs (reduce (fn [m {:keys [kind sym val]}]
                                          (if (= :var kind)
                                            (assoc m sym {:val val :doc (str "mut-" val)})
                                            m))
                                        (into {} (for [[s {:keys [val doc]}] base-vars] [s {:val val :doc doc}]))
                                        active)
                             ms (reduce (fn [m {:keys [kind dv val]}]
                                          (if (= :method kind)
                                            (assoc m dv val)
                                            m))
                                        base-methods
                                        active)]
                         {:vars vs :methods ms}))]
        (loop [[[op arg1 arg2 :as step] & more] ops
               active []
               seen-pass? false
               seen-fail? false]
          (if-not step
            (do (when (seq active) (self/discard! :all {:log-path log-path}))
                (let [live (read-live)
                      want (expected [])]
                  (when (not= want live)
                    {:step :final-cleanup :want want :live live})))
            (let [next-state
                  (case op
                    :define-var
                    (let [target (symbol (name ns-sym) (name arg1))
                          src (if (get-in base-vars [arg1 :fn?])
                                (str "(defn " arg1 " \"mut-" arg2 "\" [] " arg2 ")")
                                (str "(def ^{:doc \"mut-" arg2 "\"} " arg1 " " arg2 ")"))
                          r (self/define! target src {:log-path log-path})
                          prev-on-sym (count (filter #(and (= :var (:kind %)) (= arg1 (:sym %))) active))]
                      (props/reached! :redefined-existing (contains? base-vars arg1))
                      (props/reached! :added-new-var (not (contains? base-vars arg1)))
                      (props/reached! :stacked-two-on-same-var (pos? prev-on-sym))
                      {:active (conj active {:id (:id r) :kind :var :sym arg1 :val arg2})})

                    :define-throwing
                    (let [target (symbol (name ns-sym) (name arg1))
                          src (str "(def " arg1 " (throw (ex-info \"boom\" {})))")
                          threw? (try (self/define! target src {:log-path log-path}) false
                                      (catch Exception _ true))]
                      (props/reached! :failed-eval-rolled-back threw?)
                      (if threw?
                        {:active active}
                        {:err {:step step :reason "throwing define! did not throw"}}))

                    :define-method
                    (let [src (str "(defmethod mm " arg1 " [_] " arg2 ")")
                          r (self/define! ns-sym src {:log-path log-path})]
                      (props/reached! :defmethod-override-and-undo true)
                      {:active (conj active {:id (:id r) :kind :method :dv arg1 :val arg2})})

                    :exercise
                    (let [r (self/exercise! (if arg1 "(+ 1 2)" "(throw (ex-info \"ex-fail\" {}))") {:log-path log-path})
                          sp (or seen-pass? (:passed? r))
                          sf (or seen-fail? (not (:passed? r)))]
                      (props/reached! :exercised-pass-and-fail (and sp sf))
                      (if (= (boolean arg1) (:passed? r))
                        {:active active :seen-pass? sp :seen-fail? sf}
                        {:err {:step step :got r}}))

                    :discard-latest
                    (if (empty? active)
                      {:active active}
                      (let [want-id (:id (peek active))
                            r (self/discard! {:log-path log-path})]
                        (if (= want-id (:discarded r))
                          {:active (pop active)}
                          {:err {:step step :want want-id :got r}})))

                    :discard-idx
                    (if (empty? active)
                      {:active active}
                      (let [i (mod arg1 (count active))
                            victim (nth active i)
                            out-of-order? (< i (dec (count active)))
                            _ (self/discard! (:id victim) {:log-path log-path})]
                        (props/reached! :out-of-order-discard out-of-order?)
                        {:active (vec (remove #(= (:id victim) (:id %)) active))}))

                    :discard-all
                    (if (empty? active)
                      {:active active}
                      (do (self/discard! :all {:log-path log-path})
                          (props/reached! :discard-all true)
                          {:active []})))]
              (if (:err next-state)
                (:err next-state)
                (let [new-active (:active next-state)
                      live (read-live)
                      want (expected new-active)]
                  (if (not= want live)
                    {:step step :active new-active :want want :live live}
                    (recur more new-active
                           (if (contains? next-state :seen-pass?) (:seen-pass? next-state) seen-pass?)
                           (if (contains? next-state :seen-fail?) (:seen-fail? next-state) seen-fail?)))))))))
      (finally
        (self/reset-session! {:log-path log-path})
        (when-let [ns-obj (find-ns ns-sym)]
          (doseq [s (keys (ns-interns ns-obj))]
            (ns-unmap ns-obj s)))
        (fs/delete-tree log-dir)))))

(deftest property-live-mutation-stack-and-out-of-order-discard-match-reference-model
  (props/check "varv.self live stack & undo" 80
               (prop/for-all [ops gen-live-ops] (nil? (eval-live-trace ops)))
               :explain eval-live-trace
               :fast 60
               :reach #{:redefined-existing :added-new-var :failed-eval-rolled-back
                        :stacked-two-on-same-var :out-of-order-discard
                        :defmethod-override-and-undo :exercised-pass-and-fail :discard-all}))

;; --- Property 2: Structural rewrite-clj patching, shadow-hash & purity ---

(def ^:private gen-patch-case
  (gen/let [mode (gen/elements [:replace :append :stale-modified :stale-deleted :force-stale :defmethod])
            body-a (gen/choose 1 50)
            body-b (gen/choose 51 100)
            impure-head (gen/elements ['job 'sh 'spit])]
    {:mode mode :body-a body-a :body-b body-b :impure-head impure-head}))

(deftest property-structural-patch-preserves-neighbors-and-enforces-shadow-hash
  (props/check "varv.self structural patch & purity" 80
               (prop/for-all [{:keys [mode body-a body-b impure-head]} gen-patch-case]
                 (let [comment-line ";; keep this neighbor comment intact"
                       neighbor-fn (str "(defn neighbor [x]\n  (+ x " body-a "))")
                       target-fn (str "(defn target [x]\n  (* x " body-a "))")
                       mm-forms (str "(defmulti dispatch :t)\n\n(defmethod dispatch :a [_] " body-a ")")
                       base (str "(ns demo.mod)\n\n" comment-line "\n" neighbor-fn "\n\n" target-fn "\n\n" mm-forms "\n")
                       tracked (self/find-top-level-form base 'defn 'target)
                       new-target (str "(defn target [x]\n  (+ x " body-b "))")
                       new-helper (str "(defn fresh-helper [] " body-b ")")
                       impure-form (self/parse-single-form (str "(def x (" impure-head " \"echo hi\"))"))
                       pure-form (self/parse-single-form (str "(defn y [] (" impure-head " \"echo hi\"))"))
                       impure-warns (self/top-level-purity-warnings impure-form)
                       pure-warns (self/top-level-purity-warnings pure-form)]
                   (props/reached! :impure-def-caught (seq impure-warns))
                   (props/reached! :pure-defn-allowed (empty? pure-warns))
                   (and (boolean (seq impure-warns))
                        (empty? pure-warns)
                        (case mode
                          :replace
                          (let [{:keys [action text]} (self/patch-source-text base {:head 'defn :name 'target :source new-target :shadow-sha256 (:sha256 tracked)})]
                            (props/reached! :replaced-existing true)
                            (and (= :replaced action)
                                 (str/includes? text comment-line)
                                 (str/includes? text neighbor-fn)
                                 (str/includes? text new-target)
                                 (not (str/includes? text target-fn))))

                          :append
                          (let [{:keys [action text]} (self/patch-source-text base {:head 'defn :name 'fresh-helper :source new-helper :shadow-sha256 nil})]
                            (props/reached! :appended-new true)
                            (and (= :appended action)
                                 (str/includes? text target-fn)
                                 (str/includes? text new-helper)))

                          :stale-modified
                          (let [drifted (str/replace base target-fn (str "(defn target [x] (+ x 999))"))
                                err (ex-err #(self/patch-source-text drifted {:head 'defn :name 'target :source new-target :shadow-sha256 (:sha256 tracked)}))]
                            (props/reached! :stale-shadow-modified (= :stale-shadow err))
                            (= :stale-shadow err))

                          :stale-deleted
                          (let [deleted (str/replace base target-fn "")
                                err (ex-err #(self/patch-source-text deleted {:head 'defn :name 'target :source new-target :shadow-sha256 (:sha256 tracked)}))]
                            (props/reached! :stale-shadow-deleted (= :stale-shadow err))
                            (= :stale-shadow err))

                          :force-stale
                          (let [drifted (str/replace base target-fn (str "(defn target [x] (+ x 999))"))
                                {:keys [action text]} (self/patch-source-text drifted {:head 'defn :name 'target :source new-target :shadow-sha256 (:sha256 tracked) :force true})]
                            (props/reached! :forced-override (= :replaced action))
                            (and (= :replaced action) (str/includes? text new-target)))

                          :defmethod
                          (let [mm-tracked (self/find-top-level-form base 'defmethod 'dispatch :a)
                                new-mm (str "(defmethod dispatch :a [_] " body-b ")")
                                {:keys [action text]} (self/patch-source-text base {:head 'defmethod :name 'dispatch :dispatch-val :a :source new-mm :shadow-sha256 (:sha256 mm-tracked)})]
                            (props/reached! :defmethod-patched (= :replaced action))
                            (and (= :replaced action)
                                 (str/includes? text new-mm)
                                 (str/includes? text neighbor-fn)))))))
               :fast 60
               :reach #{:replaced-existing :appended-new :stale-shadow-modified
                        :stale-shadow-deleted :forced-override :defmethod-patched
                        :impure-def-caught :pure-defn-allowed}))

;; --- Property 3: Self-mod metrics & success/kill verdict invariants ---

(def ^:private gen-metrics-scenario
  (gen/let [scenario (gen/elements [:insufficient :pass :watch-low-ex :watch-recur :kill-yak :kill-thrash])
            n-extra (gen/choose 0 4)]
    {:scenario scenario :n-extra n-extra}))

(deftest property-self-metrics-scorecard-obeys-funnel-vent-and-verdict-invariants
  (props/check "varv.self-metrics scorecard" 60
               (prop/for-all [{:keys [scenario n-extra]} gen-metrics-scenario]
                 (let [t0 "2026-12-10T10:00:00Z"
                       t1 "2026-12-12T10:00:00Z"
                       t2 "2026-12-15T10:00:00Z"
                       mk-defs (fn [n sym]
                                 (vec (for [i (range n)]
                                        {:event "define" :id (str "m" (inc i)) :symbol sym
                                         :conversation "c1" :at t0 :vent (when (zero? i) "v1")})))
                       mk-exs (fn [n]
                                (vec (for [i (range n)]
                                       {:event "exercise" :id (str "m" (inc i)) :symbol "varv.tools/a"
                                        :conversation "c1" :at t0 :passed true :ms 5})))
                       {:keys [events vents proposals tool-calls want-status]}
                       (case scenario
                         :insufficient
                         {:events (mk-defs 3 "varv.tools/a") :vents [] :proposals [] :tool-calls {"c1" 100} :want-status :insufficient-data}

                         :pass
                         (let [n (+ 10 n-extra)]
                           {:events (concat (mk-defs n "varv.tools/a")
                                            (mk-defs 2 "varv.tools/unpromoted")
                                            (mk-exs n)
                                            [{:event "probe" :id "m1" :symbol "varv.tools/a" :ok true :ms 40 :at t1 :conversation "c1"}
                                             {:event "promote" :id "m1" :symbol "varv.tools/a" :vent "v1" :at t1 :conversation "c1"}])
                            :vents [{:id "v1" :at t0 :status "addressed" :area "grep" :sightings []}]
                            :proposals [{:text "Helper clip-lines: trim safely" :answer "accept"}
                                        {:text "Skill foo: bar" :answer "accept"}]
                            :tool-calls {"c1" 500}
                            :want-status :pass})

                         :watch-low-ex
                         (let [n (+ 10 n-extra)]
                           {:events (concat (mk-defs n "varv.tools/a")
                                            (mk-exs 2)
                                            [{:event "promote" :id "m1" :symbol "varv.tools/a" :at t1 :conversation "c1"}])
                            :vents [] :proposals [] :tool-calls {"c1" 500} :want-status :watch})

                         :watch-recur
                         (let [n (+ 10 n-extra)]
                           {:events (concat (mk-defs n "varv.tools/a")
                                            (mk-exs n)
                                            [{:event "probe" :id "m1" :symbol "varv.tools/a" :ok true :ms 30 :at t1 :conversation "c1"}
                                             {:event "promote" :id "m1" :symbol "varv.tools/a" :vent "v1" :at t1 :conversation "c1"}])
                            :vents [{:id "v1" :at t0 :status "open" :area "grep" :sightings [{:at t2 :from "W9" :text "again"}]}]
                            :proposals [] :tool-calls {"c1" 500} :want-status :watch})

                         :kill-yak
                         (let [n (+ 10 n-extra)]
                           {:events (concat (mk-defs n "varv.tools/a") (mk-exs n))
                            :vents [] :proposals [] :tool-calls {"c1" 25} :want-status :kill})

                         :kill-thrash
                         (let [n (+ 10 n-extra)]
                           {:events (concat (mk-defs n "varv.tools/a")
                                            (mk-exs n)
                                            (for [i (range n)]
                                              {:event "discard" :id (str "m" (inc i)) :symbol "varv.tools/a" :at t1 :conversation "c1"}))
                            :vents [] :proposals [] :tool-calls {"c1" 500} :want-status :kill}))
                       summary (self-metrics/summarize {:events events :vents vents :proposals proposals :tool-calls-by-conv tool-calls})
                       status (get-in summary [:verdict :status])
                       rendered (self-metrics/render summary)
                       brief-activity (skill-review/summarize-self-activity events)]
                   (props/reached! :verdict-insufficient (= :insufficient-data status))
                   (props/reached! :verdict-pass (= :pass status))
                   (props/reached! :verdict-watch (= :watch status))
                   (props/reached! :verdict-kill-yak-shave (and (= :kill-yak scenario) (= :kill status)))
                   (props/reached! :verdict-kill-thrash (and (= :kill-thrash scenario) (= :kill status)))
                   (props/reached! :candidate-surfaced (some #(= "varv.tools/unpromoted" (:symbol %)) (:candidates summary)))
                   (props/reached! :vent-eliminated (some :eliminated? (get-in summary [:vent-impact :items])))
                   (props/reached! :vent-recurred (some #(pos? (:post-sightings %)) (get-in summary [:vent-impact :items])))
                   (props/reached! :code-proposal-classified (and (pos? (get-in summary [:proposals :code]))
                                                                  (= :code (skill-review/proposal-kind "Helper clip-lines: trim safely"))))
                   (and (= want-status status)
                        (string? rendered)
                        (str/includes? rendered "varv.self scorecard")
                        (every? #(>= (:defines %) 1) brief-activity))))
               :fast 60
               :reach #{:verdict-insufficient :verdict-pass :verdict-watch
                        :verdict-kill-yak-shave :verdict-kill-thrash
                        :candidate-surfaced :vent-eliminated :vent-recurred :code-proposal-classified}))

;; --- Thin real-boundary integration: live define -> exercise -> real snabb probe -> promote ---

(deftest real-snabb-probe-and-promote-end-to-end
  (let [repo (tmp "varv-self-repo")
        log-path (str (fs/path repo "events.jsonl"))
        ns-sym 'demo.self-target
        src-file (fs/path repo "src" "demo" "self_target.clj")
        initial "(ns demo.self-target)\n\n;; keep this comment\n(defn greet\n  [who]\n  (str \"hi \" who))\n"]
    (fs/create-dirs (fs/parent src-file))
    (spit (str (fs/path repo "bb.edn")) "{:paths [\"src\"]}\n")
    (spit (str src-file) initial)
    (load-file (str src-file))
    (self/reset-session! {:log-path log-path})
    (try
      (testing "inspect returns live var metadata and tracked source shadow hash"
        (let [info (self/inspect 'demo.self-target/greet {:root repo})]
          (is (:defined? info))
          (is (= (str src-file) (:source-file info)))
          (is (string? (:tracked-sha256 info)))
          (is (str/includes? (:tracked-source info) "(str \"hi \" who)"))))

      (testing "define -> exercise -> real clean-process snabb probe -> dry-run -> promote"
        (let [proposed "(defn greet\n  [who]\n  (str \"hello \" who \"!\"))"
              m (self/define! 'demo.self-target/greet proposed {:vent "v7" :reason "add exclamation" :root repo :log-path log-path})
              ex (self/exercise! "(assert (= \"hello world!\" (demo.self-target/greet \"world\")))" {:mutation (:id m) :log-path log-path})
              prb (self/probe! {:id (:id m) :root repo :log-path log-path
                                :check-expr "(assert (= \"hello snabb!\" (demo.self-target/greet \"snabb\")))"})
              dry (self/promote! (:id m) {:repo repo :dry-run true :log-path log-path
                                          :check-expr "(assert (= \"hello dry!\" (demo.self-target/greet \"dry\")))"})]
          (is (:shadowed? m))
          (is (:passed? ex) (pr-str ex))
          (is (:ok? prb) (pr-str prb))
          (is (:ok? dry) (pr-str dry))
          (is (= initial (slurp (str src-file))) "dry-run must not modify file on disk")
          (let [promoted (self/promote! (:id m) {:repo repo :log-path log-path
                                                 :check-expr "(assert (= \"hello live!\" (demo.self-target/greet \"live\")))"})]
            (is (:ok? promoted) (pr-str promoted))
            (is (= :replaced (:action promoted)))
            (is (str/includes? (slurp (str src-file)) ";; keep this comment"))
            (let [{:keys [exit out]} (p/shell {:out :string :err :string :continue true}
                                              "snabb" "-cp" (str (fs/path repo "src"))
                                              "-e" "(require 'demo.self-target) (print (demo.self-target/greet \"fresh\"))")]
              (is (zero? exit))
              (is (= "hello fresh!" out) "fresh snabb process loads the promoted code")))))

      (testing "impure top-level def is refused by promote! without touching disk"
        (let [before (slurp (str src-file))
              m (self/define! 'demo.self-target "(def bad-job (future 1))" {:root repo :log-path log-path})]
          (is (seq (:purity-warnings m)))
          (is (= :impure-definition (ex-err #(self/promote! (:id m) {:repo repo :log-path log-path}))))
          (is (= before (slurp (str src-file))))))

      (testing "telemetry log feeds both skill-review brief and eval:self scorecard"
        (let [evts (self/read-events log-path)
              b (skill-review/brief skill-review/defaults {:vents [] :skills [] :clauses [] :self-events evts})
              score (self-metrics/summarize {:events evts :vents [] :tool-calls-by-conv {}})]
          (is (>= (count evts) 4))
          (is (str/includes? b "Recent live self-mod activity"))
          (is (str/includes? b "demo.self-target/greet"))
          (is (= 1 (get-in score [:funnel :promotes])))))
      (finally
        (self/reset-session! {:log-path log-path})
        (remove-ns ns-sym)
        (fs/delete-tree repo)))))
