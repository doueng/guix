;; bb test:host-live: the headless session host (T258) run live, as the
;; bbh-host Home service runs it, with no Emacs. bbh super host runs as its own
;; process; a controller with the real launch steps starts its Router there
;; and a Worker on a throwaway jj repo; both are real bbh acp sessions on the
;; real model, so this spends two short turns. HOME stays yours, for the
;; model's credentials; XDG_DATA_HOME and XDG_STATE_HOME are a temp root, so
;; the live controller, its Router and the bbh-super Emacs are not touched.
;; An emacsclient stub on PATH records each call and says no daemon runs;
;; the check fails on any call but that probe (emacs/alive?).
;;
;; Steps: the controller opens its Router in the host; mail from Tern (origin
;; :tern) wakes it and it answers; Tern shows that answer; a Worker starts in
;; the host, takes its brief as mail, notes, and finishes; the host ends its
;; session; nothing but the probe called emacsclient.
(ns bbh.host-live
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bbh.tern-e2e :as e2e]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def ^:private inside-var "BBH_HOST_LIVE_ROOT")
(def ^:private bbh-dir (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def ^:private bbh-bin (str (fs/path (fs/parent (fs/parent bbh-dir)) "bin" "bbh")))

(defn- until [what ms pred]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop []
      (or (pred)
          (if (> (System/currentTimeMillis) end)
            (throw (ex-info (str "timed out waiting for " what) {}))
            (do (Thread/sleep 500) (recur)))))))

(defn- said [conversations conv]
  (let [f (fs/path conversations conv "messages.jsonl")]
    (if (fs/exists? f)
      (for [l (str/split-lines (slurp (str f))) :when (not (str/blank? l))
            :let [m (try (json/parse-string l true) (catch Exception _ nil))] :when m]
        m)
      [])))

(defn- text-of [m]
  (let [c (:content m)] (if (string? c) c (str/join " " (keep :text c)))))

(defn- step [results what f]
  (let [t0 (System/currentTimeMillis)
        r (try (f) {:ok true} (catch Throwable e {:ok false :error (ex-message e)}))]
    (println (if (:ok r) "ok  " "FAIL") what (str "(" (quot (- (System/currentTimeMillis) t0) 1000) " s)"))
    (when-not (:ok r) (println (:error r)))
    (swap! results conj (assoc r :step what))
    (:ok r)))

(defn- run! [root]
  (let [data (str (fs/path root "data"))
        super-dir (str (fs/path data "bbh" "super"))
        conversations (str (fs/path data "bbh" "conversations"))
        repo (str (fs/create-dirs (fs/path root "repo")))
        results (atom [])
        host-call (requiring-resolve 'bbh.super.host/call!)
        host-log (str (fs/path root "host.log"))
        host (p/process {:out host-log :err host-log :env (into {} (System/getenv))} bbh-bin "super" "host")
        c (atom nil)]
    (p/shell {:dir repo :out :string :err :string} "jj" "git" "init")
    (spit (str (fs/path repo "README")) "live host check\n")
    (p/shell {:dir repo :out :string :err :string} "jj" "commit" "-m" "init")
    (try
      (step results "bbh super host answers on its port"
            #(until "the host" 30000 (fn [] ((requiring-resolve 'bbh.super.host/up?) super-dir))))
      (reset! c ((requiring-resolve 'bbh.super/start!) {:dir super-dir :manage-router true :scan-ms 500 :health-ms 5000}))
      (step results "the controller opens its Router in the host, not Emacs"
            #(do (until "the Router's session" 120000
                        (fn [] (some (fn [s] (and (= "router" (:conversation s)) (:sid s))) (host-call super-dir :list {}))))
                 (until "the Router to announce itself" 120000
                        (fn [] ((requiring-resolve 'bbh.inbox/agent) ((requiring-resolve 'bbh.conversation/root) (str (fs/path conversations "router"))))))))
      (step results "mail from Tern wakes the Router, which answers"
            #(let [r ((requiring-resolve 'bbh.super.client/call!) super-dir
                      {:command :say! :args {:origin :tern :text "Live check of the session host: reply with the single word pong-larch and do nothing else."}})]
               (when (:error r) (throw (ex-info (pr-str r) {})))
               (until "the Router's answer" 300000
                      (fn [] (some (fn [m] (and (= "assistant" (:role m)) (str/includes? (text-of m) "pong-larch"))) (said conversations "router"))))
               (when-not (some (fn [m] (str/includes? (text-of m) "[tern]")) (said conversations "router"))
                 (throw (ex-info "the Router did not see [tern]" {})))))
      (step results "Tern shows the hosted Router's answer"
            #(let [tern (e2e/start-tern! (e2e/tern-bin) (merge (into {} (System/getenv)) {"TERM" "xterm-256color" "TERN_BBH" "router" "TERN_LEADER" "/dev/null" "SHELL" "/bin/sh"}))]
               (try (e2e/wait-for tern "the answer" (e2e/has #"pong-larch") :ms 20000)
                    (spit (str (fs/path root "tern-router-screen.txt")) (e2e/text (:screen tern)))
                    (finally (p/destroy-tree (:proc tern))))))
      (step results "a Worker runs in the host from its brief to its end"
            #(let [call (fn [cmd args] (let [r ((requiring-resolve 'bbh.super.client/call!) super-dir {:command cmd :args args})]
                                         (when (:error r) (throw (ex-info (pr-str r) {}))) (:ok r)))
                   t (call :thread! {:title "Live host check"})
                   w (call :start-worker! {:thread t :workflow :investigation :repo repo
                                           :brief (str "This is a live check of bbh's headless session host, not real work. "
                                                       "Do not read or change any file and do not run wf. Call (super-note! \"live host ok\") "
                                                       "and then (super-failed! \"live host check finished\"), and nothing else.")})
                   conv (:conversation w)]
               (until "the Worker's session in the host" 120000
                      (fn [] (some (fn [s] (and (= conv (:conversation s)) (:sid s))) (host-call super-dir :list {}))))
               (until "the Worker to end as its brief says" 600000
                      (fn [] (let [lw (last (:workers (call :thread {:id t})))]
                               (and (#{:failed :done} (:state lw)) (str/includes? (pr-str lw) "live host check finished")))))
               (spit (str (fs/path root "worker-thread.edn")) (pr-str (call :thread {:id t})))
               (until "the host to end its session" 60000
                      (fn [] (some (fn [s] (and (= conv (:conversation s)) (:finished s) (not (:alive s)))) (host-call super-dir :list {}))))))
      (step results "nothing but the probe for a daemon called emacsclient"
            #(let [f (fs/path root "emacsclient.txt")
                   calls (when (fs/exists? f) (remove (fn [l] (str/ends-with? l "--eval t")) (str/split-lines (slurp (str f)))))]
               (when (seq calls) (throw (ex-info (str "emacsclient was called: " (str/join "; " calls)) {})))))
      (finally
        (some-> @c ((requiring-resolve 'bbh.super/stop!)))
        (p/destroy-tree host)
        (Thread/sleep 1000)))
    @results))

(defn- inside! []
  (let [root (System/getenv inside-var)
        results (run! root)
        failed (remove :ok results)]
    (println (count results) "steps," (count failed) "failed; root" root)
    (spit (str (fs/path root "results.edn")) (pr-str results))
    (System/exit (if (empty? failed) 0 1))))

(defn- outside! []
  (let [root (str (fs/create-temp-dir {:prefix "bbh-host-live"}))
        bin (fs/create-dirs (fs/path root "bin"))
        stub (fs/path bin "emacsclient")]
    (spit (str stub) (str "#!/bin/sh\necho \"$@\" >> " (fs/path root "emacsclient.txt") "\nexit 1\n"))
    (fs/set-posix-file-permissions stub "rwxr-xr-x")
    (p/exec {:env (merge (into {} (remove (fn [[k _]] (re-find #"^(BBH_|WF_)" k))) (System/getenv))
                         {inside-var root
                          "XDG_DATA_HOME" (str (fs/path root "data"))
                          "XDG_STATE_HOME" (str (fs/path root "state"))
                          "BBH_FRONTEND" "tern" "BBH_HOST" "headless" "BBH_HOST_BBH" bbh-bin
                          "BBH_TERN" (or (System/getenv "BBH_TERN") (e2e/tern-bin))
                          "TERN_BBH_SRC" (str (fs/path bbh-dir "src"))
                          "PATH" (str bin ":" (System/getenv "PATH"))}
                         (when-let [l (System/getenv "BBH_SQLITE_LIB")] {"BBH_SQLITE_LIB" l}))
             :dir bbh-dir}
            "bb" "--config" (str (fs/path bbh-dir "bb.edn")) "-m" "bbh.host-live")))

(defn -main [& _]
  (if (System/getenv inside-var) (inside!) (outside!)))
