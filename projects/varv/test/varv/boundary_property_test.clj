(ns varv.boundary-property-test
  "The promises of varv.boundary, run through the REPL's own helpers against a
  real git remote, real files and a biogate that speaks the socket's protocol:
  what a policy gates happens only after biogate said yes to exactly that, and
  a policy without the rule asks nothing and changes nothing."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [varv.hermetic :as hermetic]
            [varv.inbox :as inbox]
            [varv.jj-fixture :as jj]
            [varv.props :as props]
            [varv.runs :as runs]
            [varv.super :as super]
            [varv.super.client :as client]
            [varv.tools :as tools])
  (:import [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio ByteBuffer]
           [java.nio.channels ServerSocketChannel]))

(use-fixtures :once hermetic/own-fixture)

(def ^:private token (apply str (repeat 96 "beef")))

(defn- unhex [s]
  (String. (byte-array (map #(unchecked-byte (Integer/parseInt (apply str %) 16)) (partition 2 s))) "UTF-8"))

(defn- with-biogate
  "Call F with the socket path of a biogate that answers each request with
  @REPLY, in two writes as a stream may, and conjs {:action :args} on ASKED."
  [reply asked f]
  (let [dir (fs/create-temp-dir {:prefix "varv-gate-"})
        sock (str (fs/path dir "req.sock"))
        srv (ServerSocketChannel/open StandardProtocolFamily/UNIX)]
    (.bind srv (UnixDomainSocketAddress/of sock))
    (future
      (try
        (loop []
          (let [ch (.accept srv)
                buf (ByteBuffer/allocate 4096)
                n (.read ch buf)
                [_ action _ args] (str/split (str/trim (String. (.array buf) 0 (max n 0) "UTF-8")) #" ")
                [a b] (split-at 3 (str @reply "\n"))]
            (swap! asked conj {:action action
                               :args (into {} (map #(vec (str/split % #"=" 2)) (str/split (unhex args) #";")))})
            (doseq [part [a b]] (.write ch (ByteBuffer/wrap (.getBytes (apply str part) "UTF-8"))))
            (.close ch)
            (recur)))
        (catch Exception _ nil)))
    (try (f sock) (finally (.close srv) (fs/delete-tree dir)))))

(def ^:private verdicts
  "Each way the gate can stand, and whether the action may then happen."
  [[:unconfigured nil true]
   [:denied "DENIED no touch" false]
   [:allowed (str "OK " token) true]
   [:garbage "OK beef" false]
   [:down nil false]])

(defn- policy! [sock verdict rules & [more]]
  (let [f (client/policy-file)]
    (fs/create-dirs (fs/parent f))
    (spit (str f)
          (pr-str (cond-> (merge {:workers 2} more)
                    (not= :unconfigured verdict)
                    (assoc :capability-gates {:biogate-socket (if (= :down verdict) (str sock ".gone") sock) :rules rules}))))))

(defn- attempt [f] (try [:ran (f)] (catch clojure.lang.ExceptionInfo e [(:error (ex-data e) :threw) (ex-message e)])))

(defn- asked-ok?
  "Whether ASKED is what VERDICT calls for: one request when biogate was up and
  configured, none when it was not."
  [verdict asked]
  (= (if (#{:unconfigured :down} verdict) 0 1) (count asked)))

(def ^:private push-rules
  {:vcs.push {:action :varv_vcs_push :ttl-s 10 :bind [:repo :remote :bookmark :change-id]}})

(def ^:private spellings
  "Ways to push bookmark %2$s of the repository %1$s from another directory."
  ["cd %1$s && git push origin %2$s"
   "git -C %1$s push origin %2$s"
   "cd %1$s && GIT_TERMINAL_PROMPT=0 git push --porcelain origin %2$s 2>&1 | tail -3"
   "bash -c 'cd %1$s && git push origin %2$s:%2$s'"
   "jj -R %1$s git push -b %2$s"
   "cd %1$s && jj git push --remote origin --bookmark %2$s"
   "cd %1$s; timeout 60 jj git push --bookmark=%2$s 2>&1"])

(defn- push-world
  "A jj repository beside its git remote, which has BOOKMARK already."
  [bookmark]
  (let [root (str (fs/create-temp-dir {:prefix "varv-push-"}))
        remote (str (fs/path root "remote.git"))
        repo (str (fs/path root "repo"))]
    (jj/sh! root "git" "init" "-q" "--bare" remote)
    (jj/sh! root "jj" "git" "init" "--colocate" repo)
    (spit (str (fs/path repo "a")) "0")
    (jj/sh! repo "jj" "commit" "-m" "first")
    (jj/sh! repo "jj" "bookmark" "create" bookmark "-r" "@-")
    (jj/sh! repo "git" "remote" "add" "origin" remote)
    (jj/sh! repo "git" "push" "-q" "origin" bookmark)
    (jj/sh! repo "jj" "git" "fetch")
    (jj/sh! repo "jj" "bookmark" "track" bookmark "--remote=origin")
    {:root root :remote remote :repo repo :bookmark bookmark}))

(defn- remote-head [{:keys [remote bookmark]}]
  (str/trim (jj/sh! remote "git" "rev-parse" (str "refs/heads/" bookmark))))

(defn- commit!
  "A new commit on the bookmark, and its id."
  [{:keys [repo bookmark]} text]
  (spit (str (fs/path repo "a")) text)
  (jj/sh! repo "jj" "commit" "-m" text)
  (jj/sh! repo "jj" "bookmark" "set" bookmark "-r" "@-")
  (jj/commit-of repo bookmark))

(defn- push-failures
  "What went wrong pushing by SPELLING once under each verdict."
  [{:keys [bookmark spelling]}]
  (let [{:keys [root repo] :as world} (push-world bookmark)
        reply (atom nil) asked (atom [])]
    (try
      (with-biogate reply asked
        (fn [sock]
          (vec (for [[verdict answer may?] verdicts
                     :let [before (remote-head world)
                           tip (commit! world (name verdict))
                           _ (policy! sock verdict push-rules)
                           _ (reset! reply answer)
                           _ (reset! asked [])
                           [how detail] (attempt #(tools/sh (format spelling repo bookmark)))
                           after (remote-head world)
                           args (:args (first @asked))]
                     :let [bad (cond (not= after (if may? tip before)) :wrong-remote-head
                                     (not= how (if may? :ran :capability-denied)) :wrong-outcome
                                     (not (asked-ok? verdict @asked)) :wrong-number-of-requests
                                     (and args (not= [bookmark tip repo] (map args ["bookmark" "change-id" "repo"]))) :approved-something-else)]
                     :when bad]
                 [bad verdict detail @asked]))))
      (finally (fs/delete-tree root)))))

(deftest a-gated-push-reaches-the-remote-only-when-approved
  ;; Each spelling at least once: a sample let jj's own wording go unread.
  (doseq [[spelling bookmark] (map vector spellings (cycle ["main" "feature/x" "push-local" "v1.2"]))]
    (is (= [] (push-failures {:bookmark bookmark :spelling spelling})) spelling)))

(defn- unclear-failures
  "A line whose push the approval could not name exactly must neither ask nor push."
  [{:keys [bookmark line]}]
  (let [{:keys [root repo] :as world} (push-world bookmark)
        reply (atom (str "OK " token)) asked (atom [])]
    (try
      (with-biogate reply asked
        (fn [sock]
          (commit! world "next")
          (policy! sock :allowed push-rules)
          (let [before (remote-head world)
                [how detail] (attempt #(tools/sh (format line repo bookmark)))]
            (cond-> []
              (not= before (remote-head world)) (conj [:pushed detail])
              (not= :capability-denied how) (conj [how detail])
              (seq @asked) (conj [:asked @asked])))))
      (finally (fs/delete-tree root)))))

(deftest a-push-the-approval-cannot-name-is-refused
  (doseq [[line bookmark] (map vector ["cd %1$s && jj commit -m more && jj git push -b %2$s"
                                       "cd %1$s && git push origin %2$s && git push origin %2$s:other"
                                       "cd %1$s && B=%2$s; git push origin $B"
                                       "cd %1$s && git push nowhere %2$s"]
                               (cycle ["main" "feature/x"]))]
    (is (= [] (unclear-failures {:bookmark bookmark :line line})) line)))

(def ^:private accesses
  "Each way to touch a file of DIR/local or DIR/vault: (F dir) does it."
  {:read-lines #(with-out-str (tools/read-lines (str % "/local/key")))
   :read-dotted #(with-out-str (tools/read-lines (str % "/src/../local/key")))
   :read-symlink #(with-out-str (tools/read-lines (str % "/src/alias/key")))
   :grep #(with-out-str (tools/grep "secret" (str % "/local")))
   :grep-glob #(with-out-str (tools/grep "secret" (str % "/local/*")))
   :ls #(with-out-str (tools/ls (str % "/local")))
   :cat #(:out (tools/sh (str "cat " % "/local/key")))
   :cat-argv #(:out (tools/sh "cat" (str % "/local/key")))
   :cd-cat #(:out (tools/sh (str "cd " % " && cat local/key")))
   :cd-in #(:out (tools/sh (str "cd " % "/local; cat key")))
   :cd-ls #(:out (tools/sh (str "cd " % " && ls local")))
   :rg-e #(:out (tools/sh (str "cd " % " && grep -e secret local/key")))
   :inline-script #(:out (tools/sh (str "perl -e 'open(F, q(" % "/local/key)); print <F>'")))
   :nested #(:out (tools/sh (str "bash -c 'cat " % "/local/key'")))
   :cat-other-root #(:out (tools/sh (str "cat " % "/vault/key")))
   :cat-symlink #(:out (tools/sh (str "cat " % "/src/alias/key")))
   :job-dir #(:tail (tools/job-wait (tools/job "cat key" :dir (str % "/vault")) :ms 20000))
   :job-dir-symlink #(:tail (tools/job-wait (tools/job "cat key" :dir (str % "/src/alias")) :ms 20000))
   :write! #(tools/write! (str % "/local/key") "secret changed\n")
   :write-new #(tools/write! (str % "/local/new") "x\n")
   :edit! #(tools/edit! (str % "/local/key") "secret" "changed")
   :redirect #(tools/sh (str "echo changed > " % "/local/key"))
   :redirect-tight #(tools/sh (str "cd " % " && echo changed >>local/key"))
   :rm #(tools/sh (str "rm " % "/local/key"))})

(def ^:private bystanders
  "Commands that name local without touching it, so no policy may ask."
  {:read #(with-out-str (tools/read-lines (str % "/src/local.txt")))
   :sibling #(:out (tools/sh (str "cat " % "/localish/key")))
   :message #(:out (tools/sh (str "cd " % " && echo local")))
   :pattern #(:out (tools/sh (str "cd " % " && grep -r local src")))
   :excluded #(:out (tools/sh (str "cd " % " && rg --files --glob '!local' src")))})

(defn- local-world []
  (let [dir (str (fs/canonicalize (fs/create-temp-dir {:prefix "varv-guarded-"})))]
    (doseq [d ["local" "localish" "vault" "src"]] (fs/create-dirs (fs/path dir d)))
    (doseq [d ["local" "vault"]] (spit (str dir "/" d "/key") "secret\n"))
    (spit (str dir "/localish/key") "open\n")
    (spit (str dir "/src/local.txt") "local text\n")
    (fs/create-sym-link (fs/path dir "src" "alias") (fs/path dir "local"))
    dir))

(defn- contents [dir]
  (into {} (for [d ["local" "vault"] f (fs/list-dir (fs/path dir d))] [(str d "/" (fs/file-name f)) (slurp (str f))])))

(defn- local-failures
  "What went wrong doing ACCESS once under each verdict, each on fresh files."
  [access]
  (let [f (or (accesses access) (bystanders access))
        reply (atom nil) asked (atom [])
        run (fn [sock [verdict answer]]
              (let [dir (local-world)]
                (try
                  (policy! sock verdict {:fs.local-access {:action :varv_local_access :ttl-s 5 :bind [:path :op] :paths [(str dir "/local") (str dir "/vault")]}})
                  (reset! reply answer)
                  (reset! asked [])
                  (let [[how out] (attempt #(f dir))]
                    {:how how :out (str/replace (str out) dir "") :files (contents dir) :asked @asked
                     :paths (some-> (first @asked) :args (get "path") (str/replace dir ""))})
                  (finally (fs/delete-tree dir)))))]
    (with-biogate reply asked
      (fn [sock]
        (let [open (run sock (first verdicts))]
          (vec (for [[verdict _ may? :as v] verdicts
                     :let [r (run sock v)
                           free? (or may? (bystanders access))
                           bad (cond (not= (:how r) (if free? :ran :capability-denied)) :wrong-outcome
                                     (and free? (not= (select-keys open [:out :files]) (select-keys r [:out :files]))) :changed-by-the-gate
                                     (and (not free?) (not= {"local/key" "secret\n" "vault/key" "secret\n"} (:files r))) :touched-while-refused
                                     (and (not free?) (str/includes? (:out r) "secret\n")) :leaked
                                     (not (if (bystanders access) (empty? (:asked r)) (asked-ok? verdict (:asked r)))) :wrong-number-of-requests
                                     (and (:paths r) (not (re-find #"^/(local|vault)(/key|/new|/\*)?(,|$)" (:paths r)))) :approved-something-else)]
                     :when bad]
                 [bad verdict r])))))))

(deftest local-files-are-touched-only-when-approved
  ;; Every access under every verdict: the whole space is small enough to run.
  (doseq [access (concat (keys accesses) (keys bystanders))]
    (is (= [] (local-failures access)) (str access))))

(deftest a-biogate-that-never-answers-refuses-and-is-let-go
  (let [dir (local-world)
        sock (str (fs/path dir "req.sock"))
        srv (doto (ServerSocketChannel/open StandardProtocolFamily/UNIX) (.bind (UnixDomainSocketAddress/of sock)))
        hung-up (future (let [ch (.accept srv) buf (ByteBuffer/allocate 4096)]
                          (.read ch buf)
                          (.clear buf)
                          (.read ch buf)))]
    (try
      (policy! sock :allowed {:fs.local-access {:action :varv_local_access :ttl-s 5 :bind [:path :op] :paths [(str dir "/local")]}})
      (let [f (client/policy-file)]
        (spit (str f) (pr-str (assoc-in (edn/read-string (slurp (str f))) [:capability-gates :routing] {:laptop-timeout-ms 100 :phone-timeout-ms 100}))))
      (is (= :capability-denied (first (attempt #(tools/sh (str "cat " dir "/local/key"))))))
      (is (= -1 (deref hung-up 5000 :still-connected)))
      (finally (.close srv) (fs/delete-tree dir) (fs/delete-if-exists (client/policy-file))))))

(deftest a-policy-that-does-not-read-refuses-the-crossing
  (let [dir (local-world)]
    (try
      (policy! "/nowhere" :unconfigured {})
      (spit (str (client/policy-file)) "{:capability-gates {:rules")
      (is (not= :ran (first (attempt #(tools/sh (str "cat " dir "/local/key"))))))
      (finally (fs/delete-tree dir) (fs/delete-if-exists (client/policy-file))))))

(def ^:private budget-rules
  {:budget.override {:action :varv_budget_override :ttl-s 15 :bind [:thread-id :extra-tokens :usd-cap]}})

(def ^:private threshold 1000)

(defn- budget-world
  "A controller with Workers W1 on T1 and W2 on T2, both in a live session."
  [clock]
  (let [root (str (fs/create-temp-dir {:prefix "varv-budget-"}))
        convs (str (fs/path root "convs")) tokens (atom {})
        c (super/init-controller!
           {:dir (str (fs/path root "ctrl")) :conversations convs :single-threaded? true :skip-lock? true
            :health-ms 1000 :now #(deref clock) :notify-views! (constantly nil)
            :sessions {:machine (constantly {}) :sweep! (constantly {})}
            :launch {:workspace! (constantly root) :wf-start! (fn [_ w] (str "wf-" (:id w))) :host-up? (constantly true) :wake-host! (constantly nil)
                     :open! (fn [{:keys [conversation token]}]
                              (swap! tokens assoc conversation token)
                              (inbox/announce! {:root (str (fs/path convs conversation)) :project "p"} false)
                              conversation)}})
        owner (str/trim (slurp (str (fs/path root "ctrl" "token"))))]
    (doseq [t ["T1" "T2"]]
      (super/handle-request! c {:token owner :command :thread! :args {:title t}})
      (super/handle-request! c {:token owner :command :start-worker! :args {:thread t :workflow :investigation :brief "look" :repo root}}))
    {:c c :root root :spender (str (fs/path convs "super-W1"))
     :tokens {:owner owner :itself (@tokens "super-W1") :another (@tokens "super-W2")}}))

(defn- budget-warnings [c]
  (count (filter #(str/includes? (str (:text %)) "[Budget]") (vals (:outbox @(:state c))))))

(defn- budget-failures
  "Where the warnings W1 gets part from a model of them: one for each threshold
  its spending reaches, which only an approved override of its thread raises."
  [steps]
  (let [clock (atom 1765843200000) reply (atom nil) asked (atom [])]
    (with-biogate reply asked
      (fn [sock]
        (policy! sock :unconfigured {} {:worker-budget-tokens threshold})
        (let [{:keys [c root spender tokens]} (budget-world clock)]
          (try
            (:bad
             (reduce
              (fn [{:keys [spent limit warned? warnings]} {:keys [spend by verdict extra] :as step}]
                (let [[_ answer may?] (some #(when (= verdict (first %)) %) verdicts)
                      _ (policy! sock verdict budget-rules {:worker-budget-tokens threshold})
                      _ (reset! reply answer)
                      _ (reset! asked [])
                      r (super/handle-request! c {:token (tokens by) :command :override-budget! :args {:thread "T1" :extra-tokens extra :usd-cap 0}})
                      allowed? (and (pos? extra) (not= :another by) (if (= :unconfigured verdict) (= :owner by) may?))
                      asks? (and (pos? extra) (not= :another by) (not (#{:unconfigured :down} verdict)))
                      limit (cond-> limit allowed? (+ extra))
                      warned? (and warned? (not allowed?))
                      usage {:input spend :output 0}
                      _ (runs/append! spender @clock {:kind :llm :usage usage})
                      spent (+ spent (runs/token-equivalents usage))
                      _ (swap! clock + 5000)
                      _ (super/step-pass! c)
                      warn? (and (>= spent limit) (not warned?))
                      warnings (cond-> warnings warn? inc)
                      bad (cond (not= allowed? (contains? r :ok)) :wrong-outcome
                                (and allowed? (not= limit (:threshold (:ok r)))) :wrong-threshold
                                (not= (if asks? [{"thread-id" "T1" "extra-tokens" (str extra) "usd-cap" "0"}] []) (map :args @asked)) :approved-something-else
                                (not= warnings (budget-warnings c)) :wrong-warnings)]
                  (props/reached! :raised-after-a-warning (and allowed? (< 1 warnings)))
                  (props/reached! :refused-by-the-person (= :denied verdict))
                  (cond-> {:spent spent :limit limit :warned? (or warned? warn?) :warnings warnings}
                    bad (-> (assoc :bad [bad step r @asked (budget-warnings c) warnings]) reduced))))
              {:spent 0 :limit threshold :warned? false :warnings 0} steps))
            (finally (super/stop! c) (fs/delete-tree root))))))))

(def ^:private budget-steps
  "Steps, nine cases in ten opening with a warning, a refusal and an approved
  raise that is spent: four trials, as --fast runs, must reach both claims."
  (let [step (gen/hash-map :spend (gen/choose 0 1500)
                           :by (gen/elements [:itself :itself :owner :another])
                           :verdict (gen/frequency [[4 (gen/return :allowed)] [4 (gen/elements (map first verdicts))]])
                           :extra (gen/frequency [[8 (gen/choose 1 2000)] [1 (gen/elements [0 -5])]]))
        opening (gen/tuple (gen/hash-map :spend (gen/choose threshold 1500) :by (gen/return :itself) :verdict (gen/return :denied) :extra (gen/choose 1 2000))
                           (gen/hash-map :spend (gen/choose threshold 1500) :by (gen/elements [:itself :owner]) :verdict (gen/return :allowed)
                                         :extra (gen/elements [1 2 (dec threshold) threshold])))]
    (gen/frequency [[9 (gen/fmap (partial apply into) (gen/tuple opening (gen/vector step 0 6)))]
                    [1 (gen/vector step 1 8)]])))

(deftest a-budget-rises-only-by-what-was-approved
  (props/check "budget override" 15
               (prop/for-all [steps budget-steps]
                 (nil? (budget-failures steps)))
               :explain budget-failures :full 150 :reach [:raised-after-a-warning :refused-by-the-person]))
