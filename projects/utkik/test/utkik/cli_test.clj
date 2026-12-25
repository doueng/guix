(ns utkik.cli-test
  "bin/utkik end to end: a real `utkik serve` process on a temp data dir,
  driven by the CLI the way a person or script would, then killed with -9 and
  restarted to show the log survives."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [utkik.main :as main]
            [utkik.policy :as policy]))

(def bin (str (fs/path (-> (fs/path *file*) fs/absolutize fs/parent fs/parent fs/parent) "bin" "utkik")))

(defn- env
  "The daemon's environment: DIR, its policy file there, and only the local
  connector, so a test never syncs the live varv or agy."
  [dir]
  {"UTKIK_DATA_DIR" dir "UTKIK_CONNECTORS" "local" "UTKIK_POLICY_PATH" (str (fs/path dir "policy.edn"))})

(defn- utkik
  "Runs bin/utkik ARGS against DIR: {:exit :out :err}."
  [dir & args]
  (apply p/shell {:out :string :err :string :continue true :extra-env (env dir)} bin args))

(defn- out [dir & args]
  (let [{:keys [exit out err]} (apply utkik dir args)]
    (is (zero? exit) (str args " failed: " err))
    (str/trim out)))

(defn- serve! [dir]
  (let [proc (p/process {:extra-env (env dir) :out :string :err :string} bin "serve")]
    (loop [n 0]
      (cond (and (fs/exists? (fs/path dir "port")) (zero? (:exit (utkik dir "status")))) proc
            (> n 150) (throw (ex-info "utkik serve did not start" {:err (str (:err @(do (p/destroy proc) proc)))}))
            :else (do (Thread/sleep 100) (recur (inc n)))))))

(defn- kill-9! [proc]
  (p/shell "kill" "-9" (str (.pid ^Process (:proc proc))))
  @proc)

(deftest new-takes-any-number-of-directories
  ;; kind 1: pure argument parsing.
  (is (= {:source :agy :dirs ["/srv/a" "/srv/b"] :title "Plan" :body "go"}
         (main/new-args ["--source" "agy" "--add-dir" "/srv/a" "Plan" "--add-dir" "/srv/b" "go"]))))

(deftest cli-end-to-end
  (let [dir (str (fs/create-temp-dir {:prefix "utkik-cli"}))
        docs (fs/create-dirs (fs/path dir "docs"))
        spec (str (fs/path docs "plan.html"))
        _ (spit (str (fs/path dir "policy.edn")) (pr-str {:spec-dir (str docs)}))
        proc (serve! dir)]
    (try
      (is (str/includes? (out dir "status") "0 threads"))
      (is (= "local:L1" (out dir "new" "Buy milk" "two liters")))
      (out dir "emit" (pr-str {:command :upsert-thread!
                                :args {:source :obs :external-id "oom" :title "OOM kill"
                                       :cards [{:kind :choice :text "restart firefox?" :options ["yes" "no"] :recommended 1}
                                               {:kind :approval :text "clear swap?"}
                                               {:kind :triage :severity :high :text "disk 95%"}]}}))
      (let [listing (out dir "list")]
        (is (str/starts-with? listing "3 need you"))
        (is (str/includes? listing "NEEDS YOU"))
        (is (str/includes? listing "oom")))
      (testing "the approval gate and handles"
        (let [{:keys [exit err]} (utkik dir "send" "oom" "2")]
          (is (= 1 exit))
          (is (str/includes? err "approval-required")))
        (is (str/includes? (out dir "approve" "oom") ":dispatched")))
      (is (str/includes? (out dir "pick" "oom" "." "1") ":drafted"))
      (is (str/includes? (out dir "send" "oom") ":dispatched"))
      (is (str/includes? (out dir "triage" "obs:oom" "3" "defer" "next" "week") ":deferred"))
      (testing "only a source that can copy a session forks"
        (let [{:keys [exit err]} (utkik dir "fork" "L1" "Another")]
          (is (= 1 exit))
          (is (str/includes? err "cannot fork"))))
      (out dir "note" "L1" "oat" "milk")
      (out dir "snooze" "L1" "next" "week")
      (is (str/includes? (out dir "list") "SNOOZED"))
      (out dir "reopen" "L1")
      (out dir "archive" "L1")
      (is (not (str/includes? (out dir "list") "Buy milk")))
      (is (str/includes? (out dir "list" "--all") "Buy milk"))
      (is (str/includes? (out dir "list" "--source" "local" "--all") "ARCHIVED"))
      (out dir "unread" "oom")
      (is (str/includes? (out dir "read" "all") "obs:oom"))
      (let [shown (out dir "show" "L1")]
        (is (str/includes? shown "local:L1"))
        (is (str/includes? shown "oat milk")))
      (is (= 1 (:exit (utkik dir "bogus"))))
      (testing "a plan needs a spec file on disk, inside the spec dir"
        (out dir "ingest" "#design" "a new inbox")
        (doseq [bad [spec (str docs)]
                :let [{:keys [exit err]} (utkik dir "propose-plan" "U1" bad "The plan")]]
          (is (= 1 exit))
          (is (str/includes? err (str "no spec file " bad))))
        (is (str/includes? (out dir "ticket" "U1") ":phase :designing"))
        (spit spec "<html>the plan</html>")
        (is (str/includes? (out dir "propose-plan" "U1" spec "The plan") (policy/sha256-hex (slurp spec)))))
      (is (str/includes? (out dir "mode" "auto") ":auto"))
      (testing "kill -9 and restart: the log survives, and the mode over the policy file's"
        (let [before (out dir "list" "--all")]
          (kill-9! proc)
          (let [proc2 (serve! dir)]
            (try
              (is (= before (out dir "list" "--all")))
              (is (str/includes? (out dir "policy") "accept-mode=auto"))
              (is (= "local:L2" (out dir "new" "after restart")))
              (finally (p/destroy proc2) @proc2)))))
      (finally
        (p/destroy proc)
        (fs/delete-tree dir)))))
