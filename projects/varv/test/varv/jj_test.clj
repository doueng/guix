(ns varv.jj-test
  "The jj tab's endpoints (T260) on throwaway jj repos: the log and its pages,
  a change and its streamed diff, the op log, and the actions with the
  refusals that keep a Worker's working copy safe."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.hermetic :as hermetic]
            [varv.jj :as jj]
            [varv.jj-fixture :as fx]
            [varv.super.client]
            [varv.web :as web]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :once (fn [f] (hermetic/fixture #(fx/with-jj-identity f))))

(def ^:private sh! fx/sh!)
(def ^:private commit-of fx/commit-of)
(def ^:private repo! fx/repo!)

(def ^:private owner {"tailscale-user-login" "owner@example.com" "host" "box.example.ts.net:8443"})
(def ^:private from-page {"origin" "https://box.example.ts.net:8443" "content-type" "application/json"})

(defn- app [{:keys [dir]}]
  (web/handler (str (fs/create-temp-dir)) (constantly "owner@example.com") (varv.super.client/super-dir)
               (constantly {}) (constantly {"demo" dir})))

(defn- get-json [app uri query]
  (let [{:keys [status body]} (app {:uri uri :request-method :get :headers owner :query-string query})]
    [status (json/parse-string body true)]))

(defn- post-json [app uri body & [headers]]
  (let [{:keys [status body]} (app {:uri uri :request-method :post :headers (merge owner from-page headers)
                                     :body (java.io.ByteArrayInputStream. (.getBytes (json/generate-string body) "UTF-8"))})]
    [status (json/parse-string body true)]))

(defn- nodes [rows] (filter :commit rows))

(defn- by-title [rows prefix] (some #(when (str/starts-with? (str (:title %)) prefix) %) (nodes rows)))

(deftest the-log-shows-the-graph-with-each-changes-facts
  (let [r (repo!) a (app r)
        [status {:keys [rows more repo]}] (get-json a "/api/jj/log" "repo=demo")]
    (is (= 200 status))
    (is (= "demo" repo))
    (is (false? more))
    (testing "each node names its change, commit, author and title"
      (let [second (by-title rows "second")]
        (is (re-matches #"[k-z]+" (str (:short second) (:rest second))))
        (is (= (commit-of (:dir r) "feature") (:commit second)))
        (is (= "Test Person" (:author second)))
        (is (= "second: a file with an odd name" (:title second)) "the title is the first line")
        (is (= ["feature"] (map :name (:bookmarks second))))))
    (testing "the working copy is current, and the Worker's workspace names its thread"
      (is (:current (some #(when (:current %) %) (nodes rows))))
      (let [w (by-title rows "[T9]")]
        (is (= ["T9-1"] (:wc w)))
        (is (= ["T9"] (:threads w)))))
    (testing "jj's graph comes with every row, and with each node's second line"
      (is (every? #(string? (:graph %)) rows))
      (is (every? #(string? (:graph2 %)) (butlast (nodes rows))))
      (is (some #(re-find #"├─╯" (str (:graph2 %))) rows) "the Worker's change forks off"))))

(deftest the-log-pages-continue-the-same-graph
  (let [r (repo!) a (app r)
        [_ all] (get-json a "/api/jj/log" "repo=demo&limit=50")
        [_ p1] (get-json a "/api/jj/log" "repo=demo&limit=2")
        [_ p2] (get-json a "/api/jj/log" "repo=demo&from=2&limit=4")]
    (is (:more p1))
    (is (= 2 (count (nodes (:rows p1)))))
    (is (= (map :commit (take 4 (nodes (:rows all))))
           (map :commit (concat (nodes (:rows p1)) (nodes (:rows p2)))))
        "the second page starts where the first ended")
    (testing "a revset narrows the log"
      (let [[_ {:keys [rows]}] (get-json a "/api/jj/log" "repo=demo&revset=bookmarks()")]
        (is (= ["second: a file with an odd name"] (map :title (nodes rows))))))
    (testing "a bad revset is jj's error, not a server error"
      (let [[status body] (get-json a "/api/jj/log" "repo=demo&revset=nonsense(((")]
        (is (= 422 status))
        (is (string? (:error body)))))))

(deftest only-the-listed-repos-are-reachable
  (let [r (repo!) a (app r)]
    (is (= [200 {:repos [{:name "demo" :path (:dir r)}] :default "demo"}] (get-json a "/api/jj/repos" nil)))
    (is (= 404 (first (get-json a "/api/jj/log" "repo=/etc"))))
    (is (= 404 (first (get-json a "/api/jj/log" (str "repo=" (:dir r))))) "a path is not a name")
    (testing "without the owner's login nothing is answered"
      (is (= 403 (:status (a {:uri "/api/jj/log" :request-method :get :headers {"host" "x"}})))))))

(deftest a-change-shows-its-description-and-files
  (let [r (repo!) a (app r)
        commit (commit-of (:dir r) "description(glob:'third*')")
        [status c] (get-json a "/api/jj/change" (str "repo=demo&commit=" commit))]
    (is (= 200 status))
    (is (= "third: change a\n" (:description c)))
    (is (= [{:path "a.clj" :status "modified" :added 2 :removed 1}]
           (map #(select-keys % [:path :status :added :removed]) (:files c))))
    (is (= 400 (first (get-json a "/api/jj/change" "repo=demo&commit=@"))) "only a commit id is taken")))

(defn- serve! [r]
  (let [port (+ 20000 (rand-int 20000))
        stop (org.httpkit.server/run-server (app r) {:ip "127.0.0.1" :port port})]
    {:url (str "http://127.0.0.1:" port) :stop stop}))

(defn- get-text
  "GET as another process would, with curl: under snabb, whose server runs
  on the waits of the process, an in-process client would hold it up."
  [{:keys [url]} uri query]
  (let [{:keys [out]} (p/shell {:out :string :err :string :continue true}
                               "curl" "-sS" "-o" "-" "-w" "\n%{http_code} %{content_type}"
                               "-H" (str "tailscale-user-login: " (owner "tailscale-user-login"))
                               (str url uri "?" query))
        i (str/last-index-of out "\n")
        [status type] (str/split (subs out (inc i)) #" " 2)]
    {:status (parse-long status) :body (subs out 0 i) :headers {"content-type" type}}))

(deftest a-files-diff-is-streamed-and-cut-when-huge
  (let [r (repo!) s (serve! r)
        odd "file with \"quotes\" and spaces.txt"
        commit (commit-of (:dir r) "feature")
        q (fn [c path] (str "repo=demo&commit=" c "&path=" (java.net.URLEncoder/encode path "UTF-8")))]
    (try
      (let [{:keys [status body headers]} (get-text s "/api/jj/diff" (q commit odd))]
        (is (= 200 status))
        (is (str/starts-with? (get headers "content-type") "text/plain"))
        (is (str/includes? body "+one\n+two") "an exact path, quotes and spaces included")
        (is (not (str/includes? body "a.clj"))))
      (testing "past the cap the rest is left out, and the page is told"
        (spit (str (fs/path (:dir r) "big.txt")) (str/join "\n" (range 100000)))
        (sh! (:dir r) "jj" "commit" "-m" "big")
        (with-redefs [jj/diff-cap 10000]
          (let [{:keys [body]} (get-text s "/api/jj/diff" (q (commit-of (:dir r) "@-") "big.txt"))]
            (is (< (count body) 100000))
            (is (str/includes? body "the rest of this diff is not shown")))))
      (finally ((:stop s))))))

(def ^:private description fx/description)

(deftest actions-run-jj-and-the-log-shows-them
  (let [r (repo!) a (app r) dir (:dir r)
        third (commit-of dir "description(glob:'third*')")
        run! (fn [body] (post-json a "/api/jj/run" (assoc body :repo "demo")))]
    (testing "describe"
      (is (= 200 (first (run! {:op "describe" :rev third :message "third, described from the phone"}))))
      (is (= "third, described from the phone" (description dir "description(glob:'third,*')"))))
    (testing "a description that looks like a flag is still the description"
      (is (= 200 (first (run! {:op "describe" :rev (commit-of dir "description(glob:'third,*')") :message "--help"}))))
      (is (= "--help" (description dir "description(exact:'--help\n')")))
      (is (= 200 (first (run! {:op "describe" :rev (commit-of dir "description(exact:'--help\n')") :message "third, described from the phone"})))))
    (testing "new, then edit back"
      (let [third (commit-of dir "description(glob:'third,*')")]
        (is (= 200 (first (run! {:op "new" :rev third}))))
        (is (= [third] (str/split-lines (str/trim (sh! dir "jj" "log" "--no-graph" "-r" "@-" "-T" "commit_id ++ \"\n\"")))))
        (is (= 200 (first (run! {:op "edit" :rev (commit-of dir "feature")}))))
        (is (= (commit-of dir "feature") (commit-of dir "@")))))
    (testing "bookmark set, move and the guard on names"
      (is (= 200 (first (run! {:op "bookmark-set" :rev (commit-of dir "description(glob:'first*')") :name "topic"}))))
      (is (= (commit-of dir "description(glob:'first*')") (commit-of dir "topic")))
      (is (= 200 (first (run! {:op "bookmark-move" :rev (commit-of dir "feature") :name "topic"}))))
      (is (= (commit-of dir "feature") (commit-of dir "topic")))
      (is (= 400 (first (run! {:op "bookmark-set" :rev third :name "--allow-backwards"})))))
    (testing "undo takes back the last operation"
      (is (= 200 (first (run! {:op "undo"}))))
      (is (= (commit-of dir "description(glob:'first*')") (commit-of dir "topic"))))
    (testing "the op log lists what was done, by workspace"
      (let [[status {:keys [ops]}] (get-json a "/api/jj/oplog" "repo=demo")]
        (is (= 200 status))
        (is (some #(str/includes? (str (:args %)) "bookmark move topic") ops))
        (is (some #(= "T9" (:thread %)) ops) "the Worker's own operations name its thread")))))

(deftest rebase-squash-and-abandon
  (let [r (repo!) a (app r) dir (:dir r)
        run! (fn [body] (post-json a "/api/jj/run" (assoc body :repo "demo")))
        first-c (commit-of dir "description(glob:'first*')")]
    (sh! dir "jj" "new" first-c "-m" "side")
    (let [side (commit-of dir "@")]
      (sh! dir "jj" "new" (commit-of dir "feature"))
      (is (= 200 (first (run! {:op "rebase" :mode "revision" :rev side :onto (commit-of dir "feature")}))))
      (is (= (commit-of dir "feature") (commit-of dir "description(exact:'side\n')-")))
      (spit (str (fs/path dir "sq.txt")) "squashed\n")
      (sh! dir "jj" "describe" "-m" "to squash")
      (let [[status body] (run! {:op "squash" :rev (commit-of dir "@")})]
        (is (= 200 status) (pr-str body))
        (is (str/includes? (sh! dir "jj" "file" "list" "-r" "feature") "sq.txt")))
      (is (= 200 (first (run! {:op "abandon" :rev (commit-of dir "description(exact:'side\n')")}))))
      (is (str/blank? (sh! dir "jj" "log" "--no-graph" "-r" "description(exact:'side\n')" "-T" "commit_id"))))))

(deftest a-workers-working-copy-is-never-changed-from-here
  (let [r (repo!) a (app r) dir (:dir r)
        worker (commit-of dir "T9-1@")
        third (commit-of dir "description(glob:'third*')")
        before (description dir worker)]
    (doseq [action [{:op "describe" :rev worker :message "taken over"}
                    {:op "edit" :rev worker}
                    {:op "abandon" :rev worker}
                    {:op "squash" :rev worker}
                    {:op "rebase" :mode "revision" :rev worker :onto (commit-of dir "feature")}]]
      (testing (:op action)
        (let [[pstatus plan] (post-json a "/api/jj/plan" (assoc action :repo "demo"))
              [status body] (post-json a "/api/jj/run" (assoc action :repo "demo"))]
          (is (= 200 pstatus))
          (is (str/includes? (str (:refused plan)) "T9"))
          (is (= 409 status))
          (is (str/includes? (:error body) "T9")))))
    (is (= worker (commit-of dir "T9-1@")) "the Worker's commit is the same")
    (is (= before (description dir "T9-1@")))
    (testing "rewriting what the Worker's change sits on is allowed, and says so"
      (let [[_ plan] (post-json a "/api/jj/plan" {:repo "demo" :op "describe" :rev third :message "x"})]
        (is (nil? (:refused plan)))
        (is (= ["jj" "describe" "--message=x" third] (:argv plan)))
        (is (some #(str/includes? % "T9") (:warnings plan)))))
    (testing "undo will not take back the Worker's own operation"
      (sh! (:worker r) "jj" "describe" "-m" "[T9] wip(W9): described by the Worker")
      (let [[status body] (post-json a "/api/jj/run" {:repo "demo" :op "undo"})]
        (is (= 422 status))
        (is (re-find #"(?i)workspace" (:error body))))
      (is (= "[T9] wip(W9): described by the Worker" (description dir "T9-1@"))))))

(deftest what-the-page-sends-is-checked-before-jj-runs
  (let [r (repo!) a (app r) dir (:dir r)
        third (commit-of dir "description(glob:'third*')")
        op-count #(count (str/split-lines (sh! dir "jj" "op" "log" "--no-graph" "-T" "id ++ \"\n\"")))
        ops (op-count)]
    (doseq [body [{:op "describe" :rev "@" :message "x"}
                  {:op "abandon" :rev "all()"}
                  {:op "edit" :rev (str third " | root()")}
                  {:op "rebase" :mode "insert" :rev third :onto third}
                  {:op "push" :name "-b"}
                  {:op "rm -rf"}]]
      (is (= 400 (first (post-json a "/api/jj/run" (assoc body :repo "demo")))) (pr-str body)))
    (is (= 403 (first (post-json a "/api/jj/run" {:repo "demo" :op "undo"} {"origin" "https://evil.example"}))))
    (is (= 405 (:status (a {:uri "/api/jj/run" :request-method :get :headers owner}))))
    (is (= ops (op-count)) "nothing ran")))

(deftest push-sends-a-bookmark-to-the-remote
  (let [r (repo!) a (app r) dir (:dir r)
        bare (str (fs/path (:root r) "remote.git"))]
    (sh! (:root r) "git" "init" "--bare" "-q" bare)
    (sh! dir "jj" "git" "remote" "add" "origin" bare)
    (let [[status body] (post-json a "/api/jj/run" {:repo "demo" :op "push" :name "feature"})]
      (is (= 200 status) (pr-str body)))
    (is (= (commit-of dir "feature")
           (str/trim (sh! bare "git" "rev-parse" "refs/heads/feature"))))))
