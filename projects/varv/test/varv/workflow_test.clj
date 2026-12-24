(ns varv.workflow-test
  (:require [varv.comments :as comments]
            [varv.hermetic :as hermetic]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.heavy :as heavy]
            [varv.jj-fixture :as jj]
            [varv.props :as props]
            [varv.sysenv :as sysenv]
            [cheshire.core :as json]
            [varv.workflow :as wf]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(use-fixtures :once hermetic/fixture)

(def ^:private repro "! grep -q bug file.txt")

(defn- with-temp-state [f]
  (let [root (str (fs/create-temp-dir {:prefix "wf-state"}))]
    (with-redefs [wf/state-root (fn [] root)
                  wf/session-run-file (constantly nil)]
      (f))))

(use-fixtures :each with-temp-state)

(defn- buggy-repo []
  (let [dir (str (fs/create-temp-dir {:prefix "wf-repo"}))]
    (spit (str dir "/file.txt") "bug\n")
    dir))

(defn- fix! [dir] (spit (str dir "/file.txt") "fixed\n"))

(defn- at [id]
  (let [st (wf/status id)]
    [(:phase st) (get-in st [:visits (:phase st)])]))

(defn- evidence! [id file text]
  (spit (str (fs/path (:evidence (wf/status id)) file)) text))

(deftest bug-fix-advances-only-on-runner-evidence
  (let [repo (buggy-repo)
        id (wf/start! :bug-fix {:cwd repo :task "fix file" :repro repro})]
    (is (= [:reproduce 1] (at id)))
    (is (= :pass (:outcome (wf/attest! id "repro fails"))))
    (is (= [:diagnose 1] (at id)))
    (is (= :fail (:outcome (wf/attest! id "mechanism"))))
    (is (= [:diagnose 2] (at id)))
    (evidence! id "mechanism.md" "grep finds bug in file.txt")
    (is (= :pending (:outcome (wf/attest! id "mechanism"))))
    (is (= [:diagnose 2] (at id)))
    (wf/verdict! id "fresh-session" :pass "evidence supports the mechanism")
    (is (= :pass (:outcome (wf/attest! id "mechanism"))))
    (is (= [:implement 1] (at id)))
    (is (= :pass (:outcome (wf/attest! id "no change yet"))))
    (is (= [:verify 1] (at id)))
    (is (= :fail (:outcome (wf/attest! id "claims fixed"))))
    (is (= [:implement 2] (at id)))
    (fix! repo)
    (wf/attest! id "fix applied")
    (is (= [:verify 2] (at id)))
    (is (= :pass (:outcome (wf/attest! id "repro passes"))))
    (is (= :done (:status (wf/status id))))))

(deftest premature-fixed-claim-is-rejected
  (let [repo (buggy-repo)]
    (fix! repo)
    (let [id (wf/start! :bug-fix {:cwd repo :repro repro})]
      (is (= :fail (:outcome (wf/attest! id "already fixed"))))
      (is (= [:reproduce 2] (at id))))))

(deftest repeated-verify-failures-block-the-run
  (let [repo (buggy-repo)
        id (wf/start! :bug-fix {:cwd repo :repro repro})]
    (wf/attest! id "bug reproduces")
    (wf/attest! id "mechanism")
    (evidence! id "mechanism.md" "grep finds bug")
    (wf/verdict! id "fresh-session" :pass "supported")
    (wf/attest! id "mechanism")
    (doseq [_ (range 3)]
      (wf/attest! id "fix")
      (wf/attest! id "verify"))
    (let [st (wf/status id)]
      (is (= :blocked (:status st)))
      (is (= "phase implement exceeded 3 visits" (:block-reason st))))))

(deftest hanging-gate-fails-even-when-nonzero-was-expected
  (let [repo (buggy-repo)
        id (wf/start! :bug-fix {:cwd repo :repro "sleep 30"})
        {:keys [outcome results]} (with-redefs [wf/default-timeout-seconds 1] (wf/attest! id "repro fails"))]
    (is (= :fail outcome) "the reproduce gate expects nonzero, and a timeout's 124 must not count")
    (is (:timed-out? (first results)))
    (is (= [:reproduce 2] (at id)))))

(deftest unknown-run-is-a-clean-error
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no run named nope"
                        (wf/status "nope"))))

(deftest change-requires-a-check-command
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs --check"
                        (wf/start! :change {:cwd "."}))))

(deftest a-torn-last-journal-line-is-dropped
  (let [repo (buggy-repo)
        id (wf/start! :bug-fix {:cwd repo :repro repro})
        jf (#'wf/journal-file id)]
    (spit jf "{:type :attest :phase :reprod" :append true)
    (is (= [:reproduce 1] (at id)))
    (is (= 1 (count (str/split-lines (slurp jf)))))
    (is (= :pass (:outcome (wf/attest! id "repro fails"))))))

(deftest a-corrupt-line-before_the-end-stops-reads
  (let [repo (buggy-repo)
        id (wf/start! :bug-fix {:cwd repo :repro repro})
        jf (#'wf/journal-file id)]
    (spit jf (str "not-edn{\n" (slurp jf)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"journal corrupt at line 1"
                          (wf/status id)))))

(deftest reviewer-runs-in-a-fresh-session-and-its-verdict-is-recorded
  (let [repo (buggy-repo)
        id (wf/start! :bug-fix {:cwd repo :repro repro})
        script (str (fs/path (fs/create-temp-dir {:prefix "wf-script"}) "script.edn"))]
    (spit script (pr-str ["VERDICT: pass\nThe mechanism explains the grep result."]))
    (wf/attest! id "bug reproduces")
    (wf/attest! id "mechanism")
    (evidence! id "mechanism.md" "grep finds bug")
    (let [review (wf/review! id :model (str "script/" script))
          attested (wf/attest! id "mechanism")
          verdict-gate (second (:results attested))]
      (is (= :pass (:verdict review)))
      (is (str/starts-with? (:reviewer review) "varv-review/"))
      (is (= :pass (:outcome attested)))
      (is (str/starts-with? (:reviewer verdict-gate) "varv-review/"))
      (is (not-any? #(str/includes? (slurp (str %)) "<principle")
                    (fs/glob (fs/parent (:evidence (wf/status id))) "reviews/*/messages.jsonl"))
          "the reviewer judges the criteria, not the phase's principles")
      (let [checklist (str (fs/path wf/skills-dir "property-tests" "SKILL.md"))]
        (is (fs/exists? checklist) "the brief names a checklist that exists")
        (is (str/includes? (slurp checklist) "## Review checklist"))
        (is (some #(let [s (slurp (str %))]
                     (and (str/includes? s checklist)
                          (str/includes? s "any test file or .qnt spec")))
                  (fs/glob (fs/parent (:evidence (wf/status id))) "reviews/*/messages.jsonl"))
            "the reviewer is pointed at the testing policy and checklist for any test or .qnt diff")))))

(defn- cli [& args] (with-out-str (with-redefs [wf/default-id (constantly nil)] (apply wf/-main args))))

(def ^:private varv-dir (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))

(deftest help-prints-usage-and-start-without-a-workflow-says-what-it-needs
  (is (str/starts-with? (cli "start" "--help") "usage:"))
  (is (str/starts-with? (cli "status" "-h") "usage:"))
  (let [{:keys [exit err]} (p/shell {:dir varv-dir :out :string :err :string :continue true} "snabb" "-m" "varv.workflow" "start")]
    (is (= 1 exit))
    (is (str/starts-with? err "wf start needs a workflow, such as change or bug-fix\nusage:"))))

(deftest status-full-prints-a-phase's-principles-in-full
  (let [id (wf/start! :bug-fix {:cwd (buggy-repo) :repro repro})
        _ (wf/attest! id "bug reproduces")
        out (cli "status" id "--full")
        body (->> (str/split-lines (slurp (wf/principle-file "attack-the-premise")))
                  (drop-while #(not (str/starts-with? % "# ")))
                  (remove #(or (str/blank? %) (str/includes? % "]("))))]
    (is (= ["fix-root-causes" "attack-the-premise"] (:principles (wf/status id))))
    (is (str/includes? out "principles: fix-root-causes, attack-the-premise."))
    (is (str/includes? out "<principle name=\"fix-root-causes\">"))
    (is (seq body))
    (is (every? #(str/includes? out %) body) "every line of the principle's body is printed")
    (is (not (str/includes? out "disable-model-invocation")) "the YAML header is stripped")
    (is (not (str/includes? out "](../")) "links resolve from any directory")))

(deftest principles-are-linked-not-pasted
  (let [repo (buggy-repo)
        full "<principle name="
        started (cli "start" "bug-fix" "--task" "t" "--cwd" repo "--repro" repro)
        id (second (str/split (first (str/split-lines started)) #" "))
        entered (cli "attest" id "--claim" "reproduces")]
    (is (= [:diagnose 1] (at id)))
    (doseq [out [started entered (cli "status" id)]]
      (is (not (str/includes? out full)) "start, entering a phase and status name the principles only"))
    (is (str/includes? started (wf/principle-file "fix-root-causes")) "names come with paths")
    (is (str/includes? entered (wf/principle-file "attack-the-premise")))
    (is (str/includes? (cli "status" id "--full") full) "status --full prints the text on request")
    (is (str/includes? (wf/format-status (wf/status id)) (wf/principle-file "attack-the-premise"))
        "the brief the controller gives a new Worker links them too")))

(deftest a-done-run-prints-no-brief
  (let [dir (buggy-repo)
        id (wf/start! :investigation {:cwd dir :task "t"})
        evidence (:evidence (wf/status id))]
    (spit (str evidence "/answer.html") "done")
    (doseq [out [(cli "attest" id "--claim" "answered") (cli "status" id)]]
      (is (str/includes? out "status done") out)
      (is (not (str/includes? out "brief:")))
      (is (not (str/includes? out "<principle"))))))

(deftest reviewer-without-a-verdict-line-is-an-error
  (let [repo (buggy-repo)
        id (wf/start! :bug-fix {:cwd repo :repro repro})
        script (str (fs/path (fs/create-temp-dir {:prefix "wf-script"}) "script.edn"))]
    (spit script (pr-str ["Looks fine to me."]))
    (wf/attest! id "bug reproduces")
    (wf/attest! id "mechanism")
    (evidence! id "mechanism.md" "grep finds bug")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no VERDICT line"
                          (wf/review! id :model (str "script/" script))))))

(deftest session-dir-honors-an-explicit-directory
  (is (= "/tmp/explicit-sessions" (wf/session-dir "/tmp/workspace" "/tmp/explicit-sessions"))))

(deftest session-dir-uses-the-pi-workspace-slug
  (is (str/ends-with? (wf/session-dir "/home/engstrand/guix") "/sessions/--home-engstrand-guix--")))

(deftest routes-match-the-jev-classifier
  (let [init (slurp hermetic/init-file)
        init-block (second (re-find #"(?s)\(def routes(.*?)\(defn jev-classify-task" init))
        init-routes (set (map second (re-seq #":(\w+) \"" init-block)))
        covered (set (mapcat #(:routes (wf/load-workflow %))
                              [:bug-fix :change :investigation]))
        manual #{"pr_workflow" "session_handoff" "skill_work" "other"}
        expected (set/union covered manual)]
    (is (= expected init-routes))
    (is (empty? (set/intersection covered manual)))))

(deftest the-default-run-belongs-to-this-directory
  (let [mine (buggy-repo)
        theirs (buggy-repo)
        sub (str (fs/create-dirs (fs/path mine "sub")))
        id (wf/start! :bug-fix {:cwd mine :repro repro})
        _ (Thread/sleep 5)
        other (wf/start! :bug-fix {:cwd theirs :repro repro})]
    (is (= other (wf/latest-id)))
    (is (= id (wf/latest-id mine)))
    (is (= id (wf/latest-id sub)))
    (is (= other (wf/latest-id theirs)))
    (is (nil? (wf/latest-id (str (fs/create-temp-dir {:prefix "wf-elsewhere"})))))))

(deftest status-json-lists-phases-in-run-order
  (let [j (wf/status-json {:id "r" :workflow :change :status :active :phase :verify :check "snabb test"
                           :visits {:implement 1 :verify 1}})]
    (is (= ["implement" "verify" "review"] (map :name (:phases j))))
    (is (= "verify" (:phase j)))
    (is (= 1 (:visit j)))
    (is (= [1 1 0] (map :visits (:phases j))))
    (is (= ["added comments say why, not what (wf comments)" "command `snabb test`"] (:gates (first (:phases j)))))
    (is (= ["artifact verify.md"] (:gates (second (:phases j)))))))

(def ^:private shipped
  [:bug-fix :change :investigation :quick :skill-review])

(deftest review-model-matches-fable-workers
  (is (= wf/default-review-model (wf/review-model nil)))
  (is (= wf/sonnet-review-model (wf/review-model nil {:small-low-risk? true})))
  (is (= "claude/sonnet" (wf/review-model "claude/sonnet")))
  (with-redefs [varv.sysenv/getenv (fn [k] (when (= "VARV_MODEL" k) "claude/claude-fable-5-2"))] ; test-hygiene: ok, tests env-var precedence seam
    (is (= "claude/claude-fable-5-2" (wf/review-model nil)))
    (is (= "claude/claude-fable-5-2" (wf/review-model nil {:small-low-risk? true})))))

(deftest small-low-risk-diff-boundary-cases
  (let [small-diff "--- a/src/foo.clj\n+++ b/src/foo.clj\n@@ -1 +1 @@\n-a\n+b\n"
        big-diff (str "--- a/src/foo.clj\n+++ b/src/foo.clj\n"
                      (apply str (repeat 150 "+line\n")))
        malm-diff "--- a/malm/core.malm\n+++ b/malm/core.malm\n-a\n+b\n"
        policy-diff "--- a/desktop/configs/varv/policy.edn\n+++ b/desktop/configs/varv/policy.edn\n-a\n+b\n"
        ev (str (fs/create-temp-dir {:prefix "wf-shape"}))]
    (try
      (is (true? (wf/small-low-risk-diff? [["repo diff" small-diff]] ev)))
      (is (false? (wf/small-low-risk-diff? [["repo diff" ""]] ev)))
      (is (false? (wf/small-low-risk-diff? [["repo diff" big-diff]] ev)))
      (is (false? (wf/small-low-risk-diff? [["repo diff" malm-diff]] ev)))
      (is (false? (wf/small-low-risk-diff? [["repo diff" policy-diff]] ev)))
      (spit (str (fs/path ev "shape.md")) "boundary")
      (is (false? (wf/small-low-risk-diff? [["repo diff" small-diff]] ev)))
      (finally (fs/delete-tree ev)))))

(deftest shipped-workflows-are-valid
  (doseq [w shipped]
    (is (= [] (wf/workflow-problems (wf/load-workflow w))) (name w))))

(deftest invalid-workflows-are-rejected-with-every-problem
  (let [good (wf/load-workflow :bug-fix)
        problems (fn [f] (wf/workflow-problems (f good)))]
    (is (= [":implement :next names missing phase :verfy"]
           (problems #(assoc-in % [:phases :implement :next] :verfy))))
    (is (= [":verify :on-fail names missing phase :nope"]
           (problems #(assoc-in % [:phases :verify :on-fail] :nope))))
    (is (= [":start names missing phase :begin"] (problems #(assoc % :start :begin))))
    (is (= [":reproduce gate 0 has unknown :kind :comand"]
           (problems #(assoc-in % [:phases :reproduce :gates 0 :kind] :comand))))
    (is (re-find #"has :cmd :tset" (first (problems #(assoc-in % [:phases :reproduce :gates 0 :cmd] :tset)))))
    (is (= [":diagnose gate 0 has no string :path"]
           (problems #(update-in % [:phases :diagnose :gates 0] dissoc :path))))
    (is (= [":requires names unknown flag :repo"] (problems #(assoc % :requires [:repo]))))
    (is (= [":diagnose names missing principle \"fix-root-cause\""]
           (problems #(assoc-in % [:phases :diagnose :principles] ["fix-root-cause"]))))
    (is (= [":diagnose :principles is not a vector of strings"]
           (problems #(assoc-in % [:phases :diagnose :principles] "fix-root-causes"))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"invalid workflow bug-fix: :implement :next"
                          (wf/validate-workflow (assoc-in good [:phases :implement :next] :verfy))))))

(deftest an-unknown-phase-blocks-instead-of-finishing
  (let [wf {:phases {:a {:next :gone}}}]
    (is (= [{:type :block :phase :gone :reason "unknown phase :gone"}]
           (wf/decide wf {:phase :a :visits {:a 1}} [{:pass? true}])))))

(deftest a-run-keeps-the-definition-it-started-with
  (let [repo (buggy-repo)
        id (wf/start! :bug-fix {:cwd repo :repro repro})
        original (wf/load-workflow :bug-fix)
        edited (assoc-in original [:phases :reproduce :brief] "edited")]
    (with-redefs [wf/load-workflow (constantly edited)]
      (is (= (get-in original [:phases :reproduce :brief]) (:brief (wf/status id))))
      (is (= :pass (:outcome (wf/attest! id "repro fails"))))
      (is (= [:diagnose 1] (at id))))))

(def ^:private gate-outcome (gen/elements [{:pass? true} {:pass? false} {:pending? true}]))

(defn- expected-decide
  "Independent exact oracle for wf/decide given workflow WF, state ST, multi-gate RESULTS and CASCADED?."
  [wf st results cascaded?]
  (let [has-fail? (some #(and (not (:pass? %)) (not (:pending? %))) results)
        has-pend? (some :pending? results)
        outcome (cond has-fail? :fail has-pend? :pending :else :pass)
        phase (:phase st)
        spec (get-in wf [:phases phase])
        enter-ev (fn [target]
                   (let [visit (inc (get-in st [:visits target] 0))
                         cap (get-in wf [:phases target :max-visits] wf/default-max-visits)]
                     (if (> visit cap)
                       [{:type :block :phase target :reason (str "phase " (name target) " exceeded " cap " visits")}]
                       [{:type :enter :phase target :visit visit}])))]
    (cond (= :pending outcome) []
          (and cascaded? (= :fail outcome)) []
          (= :pass outcome) (if-let [nxt (:next spec)] (enter-ev nxt) [{:type :done}])
          :else (enter-ev (or (:on-fail spec) phase)))))

(defn- check-workflow-run [w steps]
  (let [wf (wf/load-workflow w)]
    (props/reached! w)
    (loop [st (wf/fold-event {} {:type :start :workflow (:workflow wf) :phase (:start wf)})
           [[results cascaded?] & more] steps
           k 0]
      (if (or (nil? results) (not= :active (:status st)))
        nil
        (let [actual (wf/decide wf st results :cascaded? cascaded?)
              want (expected-decide wf st results cascaded?)
              has-fail? (some #(and (not (:pass? %)) (not (:pending? %))) results)
              has-pend? (some :pending? results)]
          (props/reached! :multi-gate-fail-outranks-pending (and (> (count results) 1) has-fail? has-pend?))
          (props/reached! :cascaded-fail-noop (and cascaded? has-fail? (empty? actual)))
          (props/reached! :pending-noop (and (not has-fail?) has-pend? (empty? actual)))
          (props/reached! :entered-next (some #(= :enter (:type %)) actual))
          (props/reached! :reached-done (some #(= :done (:type %)) actual))
          (props/reached! :reached-block (some #(= :block (:type %)) actual))
          (if (not= want actual)
            {:step k :workflow w :phase (:phase st) :results results :cascaded? cascaded? :want want :actual actual}
            (recur (reduce wf/fold-event st actual) more (inc k))))))))

(deftest ^:prop property-runs-only-enter-real-phases-and-finish-from-a-terminal-pass
  (props/check "workflow transitions" 350
               (prop/for-all [w (gen/elements shipped)
                              steps (gen/vector (gen/tuple (gen/vector gate-outcome 1 4) gen/boolean) 0 40)]
                 (nil? (check-workflow-run w steps)))
               :explain check-workflow-run
               :reach #{:bug-fix :change :investigation :quick :skill-review
                        :multi-gate-fail-outranks-pending :cascaded-fail-noop :pending-noop
                        :entered-next :reached-done :reached-block}))

(deftest ^:prop re-review-note-quotes-the-last-failed-verdict-of-the-phase
  (props/check "re-review note" 200
               (prop/for-all [vs (gen/vector (gen/hash-map :phase (gen/elements [:review :diagnose])
                                                           :verdict (gen/elements [:pass :fail])
                                                           :note (gen/fmap #(str "note-" %) gen/nat))
                                             0 8)
                              phase (gen/elements [:review :diagnose])]
                 (let [expected (last (filter #(and (= phase (:phase %)) (= :fail (:verdict %))) vs))
                       out (#'wf/re-review-note vs phase)]
                   (if expected
                     (and (str/includes? out (str (:note expected) "\n")) (str/includes? out "re-review"))
                     (nil? out))))
               :reach #{}))

(defn- check-gates
  "Where #'wf/run-gates and a model of the artifact and verdict gates disagree, or nil.
  The model: an artifact passes when its file exists and is not empty; the verdict
  gate waits until the reviewer has judged this phase in this visit, then the last
  such verdict decides."
  [id size visit verdicts]
  (let [f (str (fs/path (:evidence (wf/status id)) "a.txt"))
        wf {:phases {:p {:gates [{:kind :artifact :path "a.txt"} {:kind :verdict :criteria "c"}]}}}
        st {:id id :phase :p :visits {:p visit} :verdicts verdicts}
        mine (filter #(and (= :p (:phase %)) (= visit (:visit %))) verdicts)
        want [(boolean (and size (pos? size)))
              (if (empty? mine) :pending (= :pass (:verdict (last mine))))]
        _ (fs/delete-if-exists f)
        _ (when size (spit f (apply str (repeat size "x"))))
        [a v] (#'wf/run-gates wf id st)
        actual [(:pass? a) (if (:pending? v) :pending (:pass? v))]]
    (props/reached! :empty-artifact (= 0 size))
    (props/reached! :only-other-visits-judged (and (empty? mine) (some #(= :p (:phase %)) verdicts)))
    (props/reached! :judged-twice-this-visit (> (count mine) 1))
    (when (not= want actual) {:want want :actual actual})))

(deftest ^:prop property-gates-pass-on-this-visit's-verdict-and-a-non-empty-artifact
  (let [id (wf/start! :bug-fix {:cwd (buggy-repo) :repro repro})]
    (props/check "artifact and verdict gates" 200
                 ;; Sizes are a boundary menu: no file, empty, one byte, more than a block.
                 (prop/for-all [size (gen/elements [nil 0 1 4097])
                                visit (gen/choose 1 3)
                                verdicts (gen/vector (gen/hash-map :phase (gen/elements [:p :q])
                                                                   :visit (gen/choose 1 3)
                                                                   :verdict (gen/elements [:pass :fail]))
                                                     0 6)]
                   (nil? (check-gates id size visit verdicts)))
                 :explain (partial check-gates id)
                 :reach #{:empty-artifact :only-other-visits-judged :judged-twice-this-visit})))

(deftest set-gives-a-run-the-repro-it-started-without
  (let [repo (buggy-repo)
        id (wf/start! :bug-fix {:cwd repo})]
    (is (= :fail (:outcome (wf/attest! id "no repro yet"))))
    (is (= [:reproduce 2] (at id)))
    (wf/set-commands! id {:repro repro})
    (is (= repro (:repro (wf/status id))))
    (is (= :pass (:outcome (wf/attest! id "repro fails"))))
    (is (= [:diagnose 1] (at id)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs --repro" (wf/set-commands! id {})))))

(deftest an-abandoned-run-stops-and-is-no-longer-the-default
  (let [repo (buggy-repo)
        older (wf/start! :bug-fix {:cwd repo :repro repro})
        _ (Thread/sleep 5)
        newer (wf/start! :bug-fix {:cwd repo :repro repro})]
    (is (= newer (wf/latest-id repo)))
    (wf/abandon! newer "started without the right repro")
    (is (= :abandoned (:status (wf/status newer))))
    (is (= "started without the right repro" (:abandon-reason (wf/status newer))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"run is abandoned" (wf/attest! newer "late")))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"run is abandoned" (wf/set-commands! newer {:repro "true"})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"nothing to abandon" (wf/abandon! newer nil)))
    (is (= older (wf/latest-id repo)))
    (with-redefs [wf/session-run-id (constantly newer) fs/cwd (constantly repo)]
      (is (= older (wf/default-id)) "an abandoned session run falls back to the newest live run"))
    (with-redefs [wf/session-run-id (constantly "20000101-000000-000-bug-fix") fs/cwd (constantly repo)]
      (is (= older (wf/default-id)) "a session run from another state root falls back too"))
    (is (= "abandoned" (:status (wf/status-json (wf/status newer)))))))

(def ^:private held-check
  "A check whose first call says it started, then fails once go exists. Later
  calls pass at once."
  "if mkdir first 2>/dev/null; then touch started; while [ ! -f go ]; do sleep 0.02; done; exit 1; fi")

(defn- held-attest
  "Run ID's first attest in a future, held in its gates, and wait until it is."
  [repo id]
  (let [f (future (try (wf/attest! id "held") (catch clojure.lang.ExceptionInfo e (ex-message e))))]
    (while (not (fs/exists? (str repo "/started"))) (Thread/sleep 10))
    f))

(deftest an-attest-records-nothing-when-the-run-was-abandoned-while-its-gates-ran
  (let [repo (buggy-repo)
        id (wf/start! :change {:cwd repo :task "t" :check held-check})]
    (let [held (held-attest repo id)]
      (wf/abandon! id "stop")
      (spit (str repo "/go") "")
      (is (re-find #"moved while the gates ran" @held))
      (is (= :abandoned (:status (wf/status id)))))))

(deftest an-attest-records-nothing-when-another-attest-moved-the-run
  (let [repo (buggy-repo)
        id (wf/start! :change {:cwd repo :task "t" :check held-check})]
    (let [held (held-attest repo id)]
      (is (= [:implement :verify] (mapv :phase (:steps (wf/attest! id "fast")))) "the pass cascades into verify")
      (spit (str repo "/go") "")
      (is (re-find #"moved while the gates ran" @held))
      (is (= [:verify 1] (at id))))))

(deftest one-attest-passes-every-gate-that-is-ready
  (let [repo (buggy-repo)
        id (wf/start! :change {:cwd repo :task "t" :check "true"})]
    (is (= [:implement 1] (at id)) "change starts at the work; shape.md is no gate")
    (evidence! id "verify.md" "<p>seen</p>")
    (let [r (wf/attest! id "done, verified")]
      (is (= [[:implement :pass] [:verify :pass] [:review :pending]] (mapv (juxt :phase :outcome) (:steps r))))
      (is (= :pending (:outcome r)))
      (is (= [:review 1] (at id))))
    (wf/verdict! id "person" :pass "fine")
    (is (= [[:review :pass]] (mapv (juxt :phase :outcome) (:steps (wf/attest! id "reviewed")))))
    (is (= :done (:status (wf/status id))))))

(deftest an-early-attest-costs-no-visit-of-the-phase-it-cascades-into
  (let [repo (buggy-repo)
        id (wf/start! :change {:cwd repo :task "t" :check "true"})
        r (wf/attest! id "implemented")]
    (is (= [[:implement :pass] [:verify :fail]] (mapv (juxt :phase :outcome) (:steps r))))
    (is (= [:verify 1] (at id)) "verify.md was missing, but the cascaded fail did not re-enter verify")
    (is (= :fail (:outcome (wf/attest! id "still nothing"))))
    (is (= [:verify 2] (at id)) "an attest made in verify fails as before")
    (let [out (cli "attest" id "--claim" "again")]
      (is (str/includes? out "attest: fail") "a single step prints as before"))))

(deftest a-run-started-with-the-ordered-definition-keeps-its-order
  (let [repo (buggy-repo)
        ordered {:workflow :change :requires [:check] :start :shape
                 :phases {:shape {:brief "Name the shape." :gates [{:kind :artifact :path "shape.md"}] :next :implement}
                          :implement {:brief "Implement." :gates [{:kind :command :cmd :check :expect :zero}] :next :verify}
                          :verify {:brief "Verify." :gates [{:kind :artifact :path "verify.md"}] :next nil}}}
        id (with-redefs [wf/load-workflow (constantly ordered)] (wf/start! :change {:cwd repo :task "t" :check "true"}))]
    (evidence! id "shape.md" "s")
    (evidence! id "verify.md" "v")
    (is (= [:shape] (mapv :phase (:steps (wf/attest! id "shape")))) "no :cascade, so one phase per attest")
    (is (= [:implement 1] (at id)))
    (is (= [:implement] (mapv :phase (:steps (wf/attest! id "implemented")))) "verify.md is ready, but the run still stops at verify")
    (is (= [:verify 1] (at id)))
    (wf/attest! id "verified")
    (is (= :done (:status (wf/status id))))))

(deftest the-diagnosis-review-observes-until-its-date
  (let [repo (buggy-repo)
        id (wf/start! :bug-fix {:cwd repo :task "t" :repro repro})]
    (wf/attest! id "reproduces")
    (evidence! id "mechanism.md" "m")
    (wf/verdict! id "reviewer" :fail "correlation only")
    (with-redefs [wf/today (constantly "2026-12-10")]
      (let [r (wf/attest! id "mechanism")
            g (second (:results r))]
        (is (= :pass (:outcome r)) "a fail verdict does not block while the review observes")
        (is (= {:observed :fail :observe-until "2026-12-23" :pass? true} (select-keys g [:observed :observe-until :pass?])))
        (is (str/includes? (wf/describe-gate g) "recorded only"))))
    (is (= [:implement 1] (at id)))
    (fix! repo)
    (wf/attest! id "fixed")
    (wf/attest! id "repro passes")
    (is (= :done (:status (wf/status id))))
    (let [[row] (wf/observed-rows)]
      (is (= {:run id :workflow :bug-fix :phase :diagnose :verdicts [:fail] :status :done
              :implement-visits 1 :verify-visits 1 :verify-first :pass}
             row))
      (is (= {:fail {:runs 1 :done 1 :verify-first-pass 1 :verify-reached 1 :mean-implement-visits 1.0}}
             (wf/observe-summary [row])))
      (is (re-find #"fail +1 runs, +1 done, verify passed first try in 1 of 1" (cli "observe" "--workflow" "bug-fix"))))))

(deftest after-its-date-the-diagnosis-review-blocks-again
  (let [repo (buggy-repo)
        id (wf/start! :bug-fix {:cwd repo :task "t" :repro repro})]
    (wf/attest! id "reproduces")
    (evidence! id "mechanism.md" "m")
    (wf/verdict! id "reviewer" :fail "correlation only")
    (with-redefs [wf/today (constantly "2026-12-23")]
      (is (= :fail (:outcome (wf/attest! id "mechanism")))))
    (is (= [:diagnose 2] (at id)))
    (is (empty? (wf/observed-rows)))))

(deftest an-observe-date-must-be-a-date
  (is (= [":diagnose gate 1 has :observe-until \"soon\", not a yyyy-mm-dd date"]
         (wf/workflow-problems (assoc-in (wf/load-workflow :bug-fix) [:phases :diagnose :gates 1 :observe-until] "soon")))))

(defn- hold-lock!
  "A flock(1) process holding LOCK until its stdin closes, returned once
  /proc/locks shows it held."
  [lock]
  (let [proc (p/process {:err :string} "flock" lock "cat")]
    (hermetic/wait-for #(:holder (heavy/queue-now lock)))
    proc))

(def ^:private self-check
  "A check.sh with the heavy/self-marker line: with every step cached (the
  file cached) it passes without a slot, else it takes the slot itself, as
  varv's check.sh does, with varv.heavy/reexec-held!."
  (str "#!/bin/sh\n# varv-heavy: self\n[ -e cached ] && exit 0\n"
       "[ -n \"$VARV_HEAVY_SLOT\" ] || exec snabb -e \"(babashka.classpath/add-classpath \\\"" (fs/path hermetic/varv-dir "src")
       "\\\") (require 'varv.heavy) (varv.heavy/reexec-held! [\\\"./check.sh\\\"])\"\n"
       "[ -e slow ] && sleep 60\nexit $(cat exit)\n"))

(defn- check-slot-waits
  "Where a quick run's `wf attest`s disagree with the model, or nil. Each step
  is [busy? exit cached?]: both heavy slots held through the attest's 1 s slot
  wait, or :cancel or :stop when the person takes the check out of the queue
  while it waits or runs, :kill when a signal ends the waiting check, or :late
  when the slots free up while it waits, the exit of the run's ./check.sh and, when SELF? makes it self-check,
  whether its steps are all cached. The model: a busy step never runs the
  check, so its gate is queued and the phase keeps its visit, as it does when the
  person takes the check out or a signal ends its wait, unless the
  self-slotted check is all cached, which needs no slot and passes; a free or
  late step runs it, so exit 0 finishes the run and any other exit, 75 among them,
  fails and spends a visit, blocking past the third. Real wf processes and
  flock holders."
  [self? steps]
  (let [let-go! (fn [holders] (doseq [h holders] (.close ^java.io.OutputStream (:in h)) @h))
        while-waiting!
        (fn [lock how holders]
          (let [entry #(first (if (= :stop how) (heavy/running lock) (heavy/waiting lock)))
                ;; Loaded by other work, wf takes seconds to reach the slot.
                there? (some true? (repeatedly 15 #(hermetic/wait-for (comp some? :id entry))))]
            (when there?
              (case how
                :cancel (heavy/cancel! lock (:id (entry)))
                :stop (heavy/stop! lock (:id (entry)))
                :kill (p/shell {:continue true} "kill" "-TERM" (str (:pid (entry))))
                :late (let-go! holders)))))
        dir (str (fs/create-temp-dir {:prefix "wf-slot"}))
        repo (str (fs/path dir "repo"))
        lock (str (fs/path dir "heavy.lock"))
        env (merge (sysenv/getenv) {"XDG_STATE_HOME" (str (fs/path dir "state")) "VARV_HEAVY_LOCK" lock
                                    "VARV_HEAVY_TIMEOUT_S" "1"})
        wf-cli (fn [env & args] (apply p/shell {:env env :dir repo :out :string :err :string :continue true}
                                   (str (fs/path hermetic/bin-dir "wf")) args))
        _ (fs/create-dirs repo)
        _ (spit (str (fs/path repo "check.sh")) (if self? self-check "#!/bin/sh\n[ -e slow ] && sleep 60\nexit $(cat exit)\n"))
        _ (fs/set-posix-file-permissions (str (fs/path repo "check.sh")) "rwxr-xr-x")
        id (second (re-find #"run (\S+)" (:out (wf-cli env "start" "quick" "--task" "t" "--check" "./check.sh" "--cwd" repo))))
        found (loop [[[busy? exit cached? :as step] & more] steps, model {:visit 1 :status "active"}]
                (when (and step (= "active" (:status model)))
                  (spit (str (fs/path repo "exit")) (str exit))
                  (if cached? (spit (str (fs/path repo "cached")) "") (fs/delete-if-exists (fs/path repo "cached")))
                  (if (= :stop busy?) (spit (str (fs/path repo "slow")) "") (fs/delete-if-exists (fs/path repo "slow")))
                  (let [holders (when (#{true :cancel :kill :late} busy?) [(hold-lock! lock) (hold-lock! (heavy/second-lock-file lock))])
                        waits? (and (keyword? busy?) (not (and self? cached?)))
                        late? (= :late busy?)
                        taken-out? (and waits? (not late?))
                        out (try (let [attest (future (:out (wf-cli (cond-> env waits? (assoc "VARV_HEAVY_TIMEOUT_S" "120"))
                                                                    "attest" id "--claim" "c")))]
                                   (when waits? (while-waiting! lock busy? holders))
                                   @attest)
                                 (finally (let-go! holders)))
                        st (json/parse-string (:out (wf-cli env "status" id "--json")))
                        exit (if (and self? cached?) 0 exit)
                        [outcome model] (cond (and self? cached?) ["pass" (assoc model :status "done")]
                                              (and busy? (not late?)) ["pending" model]
                                              (zero? exit) ["pass" (assoc model :status "done")]
                                              (= 3 (:visit model)) ["fail" (assoc model :status "blocked")]
                                              :else ["fail" (update model :visit inc)])
                        want [outcome (:visit model) (:status model)]
                        actual [(second (re-find #"attest: (\w+)" out)) (get st "visit") (get st "status")]]
                    (props/reached! :queued (true? busy?))
                    (props/reached! :cancelled (and (= :cancel busy?) taken-out?))
                    (props/reached! :stopped (and (= :stop busy?) taken-out?))
                    (props/reached! :killed-while-waiting (and (= :kill busy?) taken-out?))
                    (props/reached! :own-exit-143-after-a-wait-fails (and late? waits? (= 143 exit)))
                    (props/reached! :self-queued (and self? busy? (not cached?)))
                    (props/reached! :self-cached-skips-a-busy-slot (and self? busy? cached?))
                    (props/reached! :self-own-exit-fails (and self? (not busy?) (not cached?) (pos? exit)))
                    (props/reached! :own-exit-75-fails (and (not busy?) (= 75 exit)))
                    (if (= want actual)
                      (recur more model)
                      {:step step :want want :actual actual :out out}))))]
    (fs/delete-tree dir)
    found))

(deftest ^:prop property-a-slot-wait-timeout-is-queued-and-spends-no-visit
  (let [step (gen/tuple gen/boolean (gen/elements [0 1 75]) (gen/frequency [[3 (gen/return false)] [1 (gen/return true)]]))
        ;; Every non-finishing step in some order, so each run queues and
        ;; fails on the check's own 75, then TAIL.
        steps (fn [tail]
                (gen/let [pre (gen/shuffle [[true 0 false] [true 1 false] [true 75 false] [:cancel 1 false] [:stop 1 false] [:kill 1 false] [:late 143 false] [false 75 false]])
                          tail tail]
                  (concat pre tail)))
        disagreement (fn [plain self] (or (check-slot-waits false plain) (check-slot-waits true self)))]
    ;; Each trial runs a plain check, with a random tail, and a self-slotted
    ;; one, which a busy all-cached step finishes, so no run misses either.
    (props/check "heavy slot waits" 2
                 (prop/for-all [plain (steps (gen/vector step 0 4))
                                self (steps (gen/return [[true 1 true]]))]
                   (nil? (disagreement plain self)))
                 :explain disagreement
                 :full 5
                 :fast 1
                 :reach #{:queued :cancelled :stopped :killed-while-waiting :own-exit-143-after-a-wait-fails :own-exit-75-fails :self-queued :self-cached-skips-a-busy-slot :self-own-exit-fails})))

(defn- temp-jj-repo! []
  (let [dir (str (fs/create-temp-dir {:prefix "wf-jj-cache"}))]
    (spit (str (fs/path dir "a.txt")) "v1\n")
    (doseq [args [["git" "init"] ["commit" "-m" "init"]]]
      (let [{:keys [exit err]} (apply p/shell {:dir dir :out :string :err :string :continue true} "jj" args)]
        (when-not (zero? exit) (throw (ex-info (str "jj " args ": " err) {})))))
    dir))

(defn- check-stale-fails
  "Where a change run and a model of its reviews disagree after a step of
  STEPS, or nil. The model holds what the reviewer saw as plain values, the
  file's text and the evidence diff's: an attest on a fail is refused, moving
  nothing, exactly when they differ from now; otherwise the fail sends the run
  back to implement, blocking past the third visit. Real jj repo and scripted
  reviewer."
  [steps]
  (let [repo (temp-jj-repo!)
        jj! (fn [& args] (apply p/shell {:dir repo :out :string :err :string} "jj" args))
        _ (jj! "bookmark" "create" "main" "-r" "@-")
        id (wf/start! :change {:cwd repo :task "t" :check "true"})
        script (str (fs/path (fs/create-temp-dir {:prefix "wf-script"}) "script.edn"))
        attempt (fn [f] (try (f) (catch clojure.lang.ExceptionInfo e (ex-message e))))]
    (evidence! id "verify.md" "<p>seen</p>")
    (loop [[[op v :as step] & more] steps
           m {:now {:file 1 :evidence nil} :phase :implement :visit 1 :status :active}]
      (when (and step (= :active (:status m)))
        (let [{:keys [now seen verdict phase visit]} m
              result (attempt #(case op
                                 :edit (spit (str (fs/path repo "a.txt")) (str "v" v "\n"))
                                 :evidence (evidence! id "other.diff" (str "diff " v "\n"))
                                 :commit (jj! "commit" "-m" "only the message moves")
                                 :review (do (spit script (pr-str [(str "VERDICT: " (name v) "\nBecause.")]))
                                             (wf/review! id :model (str "script/" script)))
                                 :attest (wf/attest! id "done")))
              stale? (and (= :attest op) (= :fail verdict) (not= now seen))
              m (case op
                  :edit (assoc-in m [:now :file] v)
                  :evidence (assoc-in m [:now :evidence] v)
                  :commit (assoc m :committed? true)
                  :review (cond-> m (= :review phase) (assoc :verdict v :seen now :committed? false))
                  :attest (cond stale? m
                                (= :implement phase) (assoc m :phase :review)
                                (= :pass verdict) (assoc m :status :done)
                                (and (= :fail verdict) (= 3 visit)) (assoc m :status :blocked :verdict nil)
                                (= :fail verdict) (assoc m :phase :implement :visit (inc visit) :verdict nil)
                                :else m))
              st (wf/status id)
              refused? (and (string? result) (str/includes? result "run wf review first"))
              want [stale? (:status m) (:phase m) (:visit m)]
              actual [refused? (:status st) (:phase st) (get-in st [:visits :implement])]]
          (when (= :attest op)
            (props/reached! :refused-after-edit (and stale? (not= (:file now) (:file seen))))
            (props/reached! :refused-after-evidence-diff (and stale? (= (:file now) (:file seen))))
            (props/reached! :fail-on-the-reviewed-diff (and (= :fail verdict) (not stale?)))
            (props/reached! :fail-after-a-message-only-change (and (= :fail verdict) (not stale?) (:committed? m)))
            (props/reached! :passed-after-a-refusal (and (= :pass verdict) (:refused? m))))
          (if (= want actual)
            (recur more (cond-> m stale? (assoc :refused? true)))
            {:step step :want want :actual actual :result result}))))))

(deftest ^:prop property-an-attest-on-a-fail-the-diff-outdated-is-refused-and-spends-no-visit
  (let [change (gen/one-of [(gen/tuple (gen/return :edit) (gen/choose 1 3))
                            (gen/tuple (gen/return :evidence) (gen/choose 1 2))
                            (gen/return [:commit])])
        ;; A round reviews and changes something before it attests. Its first
        ;; attest reaches the review, or repeats one that was refused.
        round (gen/let [attests (gen/choose 0 2)
                        v (gen/frequency [[4 (gen/return :fail)] [1 (gen/return :pass)]])
                        changes (gen/vector change 0 3)]
                (concat (repeat attests [:attest]) [[:review v]] changes [[:attest]]))
        ;; Every trial has a fail the diff outdated, refused, then a fail only
        ;; a commit followed, which counts; then random rounds and, unless they
        ;; ended the run, a pass. Independent rounds missed a reach claim in
        ;; about 1 of 7 runs.
        steps (gen/let [outdate (gen/one-of [(gen/tuple (gen/return :edit) (gen/choose 2 3))
                                             (gen/tuple (gen/return :evidence) (gen/choose 1 2))])
                        rounds (gen/vector round 0 3)]
                (vec (concat [[:attest] [:review :fail] outdate [:attest] [:review :fail] [:commit] [:attest]]
                             (apply concat rounds)
                             [[:attest] [:review :pass] [:attest]])))]
    (props/check "stale review fails" 12
                 (prop/for-all [steps steps]
                   (nil? (check-stale-fails steps)))
                 :explain check-stale-fails
                 :fast 5
                 :reach #{:refused-after-edit :refused-after-evidence-diff :fail-on-the-reviewed-diff
                          :fail-after-a-message-only-change :passed-after-a-refusal})))

(deftest check-cache-skips-duplicate-runs-on-unchanged-jj-tree-and-invalidates-on-edit-or-dep-change
  (let [repo (temp-jj-repo!)
        dep (temp-jj-repo!)
        runs-file (str (fs/path (fs/create-temp-dir {:prefix "wf-runs"}) "n"))
        _ (fs/create-dirs (fs/path repo "deps"))
        _ (fs/create-sym-link (fs/path repo "deps" "virke") dep)
        ;; Ignore deps/ so changing the symlinked dep tests dep-tree tracking separately from repo tree_id.
        _ (spit (str (fs/path repo ".gitignore")) "deps/\n")
        cmd (str "echo x >> " runs-file " && echo ok-run")
        id1 (wf/start! :quick {:cwd repo :task "t1" :check cmd})
        r1 (wf/attest! id1 "first run")
        id2 (wf/start! :quick {:cwd repo :task "t2" :check cmd})
        r2 (wf/attest! id2 "second run on identical tree")]
    (is (= :pass (:outcome r1)))
    (is (not (:cached? (first (:results r1)))))
    (is (= :pass (:outcome r2)))
    (is (:cached? (first (:results r2))))
    (is (= 1 (count (str/split-lines (slurp runs-file)))) "identical tree skips re-running the check")
    ;; Mutating a file in the repo invalidates the cache.
    (spit (str (fs/path repo "a.txt")) "v2\n")
    (let [id3 (wf/start! :quick {:cwd repo :task "t3" :check cmd})
          r3 (wf/attest! id3 "after repo edit")]
      (is (= :pass (:outcome r3)))
      (is (not (:cached? (first (:results r3)))))
      (is (= 2 (count (str/split-lines (slurp runs-file))))))
    ;; Mutating a linked dep repo invalidates the cache too.
    (spit (str (fs/path dep "a.txt")) "dep-v2\n")
    (p/shell {:dir dep :out :discard :err :discard} "jj" "status")
    (let [id4 (wf/start! :quick {:cwd repo :task "t4" :check cmd})
          r4 (wf/attest! id4 "after dep edit")]
      (is (= :pass (:outcome r4)))
      (is (not (:cached? (first (:results r4)))))
      (is (= 3 (count (str/split-lines (slurp runs-file))))))
    ;; WF_FRESH=1 forces a live run even when the tree is unchanged.
    (let [id5 (wf/start! :quick {:cwd repo :task "t5" :check cmd})
          r5 (with-redefs [sysenv/getenv (let [orig sysenv/getenv] ; test-hygiene: ok, env override for WF_FRESH bypass boundary
                                           (fn ([k] (if (= k "WF_FRESH") "1" (orig k))) ([] (assoc (orig) "WF_FRESH" "1"))))]
               (wf/attest! id5 "fresh forced"))]
      (is (= :pass (:outcome r5)))
      (is (not (:cached? (first (:results r5)))))
      (is (= 4 (count (str/split-lines (slurp runs-file))))))))

(defn- check-landed-left-out
  "What a review packet and the comment gate's diff wrongly hold or miss of
  the files committed in a repo with LANDED commits on main and OWN above
  them, or nil. PUSHED of the landed ones are on a remote's main, none in a
  repo with no remote. Each commit adds a file named after it, and DIRTY? puts
  one more in the working copy. With TRUNK? false no bookmark says what landed."
  [{:keys [landed own pushed dirty? trunk?]}]
  (let [root (str (fs/create-temp-dir {:prefix "wf-landed"}))
        repo (str (fs/path root "repo"))
        jj! (fn [& args] (apply jj/sh! repo "jj" args))
        add! #(spit (str (fs/path repo %)) (str % "\n"))
        commit! (fn [f] (add! f) (jj! "commit" "-m" f))
        names (fn [kind n] (mapv #(str kind % ".txt") (range n)))
        landed-files (names "landed" landed)
        own-files (names "own" own)]
    (try
      (jj/sh! root "jj" "git" "init" repo)
      (doseq [[i f] (map-indexed vector landed-files)]
        (commit! f)
        (when trunk? (jj! "bookmark" "set" "main" "-r" "@-"))
        (when (and trunk? (= (inc i) pushed))
          (jj/sh! root "git" "init" "--bare" "-q" "-b" "main" "remote.git")
          (jj! "git" "remote" "add" "origin" (str (fs/path root "remote.git")))
          (jj! "bookmark" "track" "main" "--remote" "origin")
          (jj! "git" "push" "--bookmark" "main")))
      (run! commit! own-files)
      (when dirty? (add! "dirty.txt"))
      (let [own-files (cond-> own-files dirty? (conj "dirty.txt"))
            want (if trunk? (set own-files) (set (take-last (if dirty? 5 4) (concat landed-files own-files))))
            files (fn [text] (set (map second (re-seq #"(?m)^diff --git a/(\S+)" (str text)))))
            packet (files (#'wf/review-packet repo nil))
            gate (comments/repo-diff repo)]
        (cond (not= want packet) {:packet packet :want want}
              (and trunk? (not= want (files (:diff gate)))) {:gate gate :want want}
              (and (not trunk?) (not (:skipped gate))) {:gate gate :want :skipped}))
      (finally (fs/delete-tree root)))))

(deftest ^:prop property-a-review-and-the-comment-gate-see-only-commits-that-have-not-landed
  (let [repo (gen/let [trunk? (gen/frequency [[5 (gen/return true)] [1 (gen/return false)]])
                       landed (gen/choose 1 4)
                       pushed (gen/one-of [(gen/return 0) (gen/choose 1 landed)])
                       own (gen/choose 0 6)
                       dirty? gen/boolean]
               {:trunk? trunk? :landed landed :pushed (if trunk? pushed 0) :own own :dirty? dirty?})
        ;; One repo aimed at each kind of trunk, and two drawn freely.
        repos (gen/tuple (gen/fmap #(assoc % :trunk? true :pushed 0) repo)
                         (gen/fmap #(assoc % :trunk? true :landed (inc (:landed %)) :pushed 1) repo)
                         (gen/fmap #(assoc % :trunk? false :pushed 0) repo)
                         repo repo)
        wrong (fn [cases] (keep #(some-> (check-landed-left-out %) (assoc :case %)) cases))]
    (props/check "landed commits left out" 4
                 (prop/for-all [cases repos]
                   (doseq [{:keys [trunk? landed pushed own dirty?]} cases]
                     (props/reached! :no-remote (and trunk? (zero? pushed)))
                     (props/reached! :main-ahead-of-its-remote (and trunk? (< 0 pushed landed)))
                     (props/reached! :no-trunk (not trunk?))
                     (props/reached! :own-work (or dirty? (pos? own))))
                   (empty? (wrong cases)))
                 :explain wrong
                 :fast 2
                 :reach #{:no-remote :main-ahead-of-its-remote :no-trunk :own-work})))

(deftest review-pre-bundles-diff-commits-and-evidence-in-turn-one
  (let [repo (temp-jj-repo!)
        _ (spit (str (fs/path repo "a.txt")) "v2-fixed\n")
        id (wf/start! :change {:cwd repo :task "update a" :check "echo check-green-42"})
        script (str (fs/path (fs/create-temp-dir {:prefix "wf-rev-pkt"}) "script.edn"))]
    (spit script (pr-str ["VERDICT: pass\nPre-bundled diff and gate log look sound."]))
    (evidence! id "shape.md" "Boundary: a.txt carries v2-fixed")
    (evidence! id "verify.md" "<h1>verified</h1>")
    (is (= :pending (:outcome (wf/attest! id "done"))))
    (let [review (wf/review! id :model (str "script/" script))
          msgs (apply str (map #(slurp (str %)) (fs/glob (fs/parent (:evidence (wf/status id))) "reviews/*/messages.jsonl")))]
      (is (= :pass (:verdict review)))
      (is (str/includes? msgs "Pre-bundled review packet:"))
      (is (str/includes? msgs "v2-fixed"))
      (is (str/includes? msgs "Boundary: a.txt carries v2-fixed"))
      (is (str/includes? msgs "check-green-42")))))
