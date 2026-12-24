#!/usr/bin/env snabb
;; guix-builder's live status page. Serves, on loopback (tailscale serve
;; publishes it on the tailnet at :10000):
;;   /             index.html: the page, built by malm (site/build.clj in
;;                 ~/projects/malm, -o here); its verdicts are malm's, in wasm
;;   /status.json  the builder's facts, read now, cached 5 s: no verdicts
;; Reads only world-readable state: /proc, /etc/passwd, /var/log/guix/drvs
;; and /var/lib/prebuild, so it runs as its own unprivileged user.
;; Usage: status.bb serve [--port 8791] [--page index.html] | status.bb json
(ns builder-site
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [org.httpkit.server :as http]))

(def here (str (fs/parent (fs/absolutize *file*))))

(def default-paths
  {:proc "/proc" :passwd "/etc/passwd" :drvs "/var/log/guix/drvs"
   :prebuild "/var/lib/prebuild" :store "/gnu/store"})

(defn- slurp-opt [f] (try (slurp (str f)) (catch Exception _ nil)))

;; --- parsers: text in, data out

(defn loadavg [text]
  (mapv parse-double (take 3 (str/split (str/trim text) #"\s+"))))

(defn uptime-s [text]
  (long (parse-double (first (str/split (str/trim text) #"\s+")))))

(defn meminfo
  "MemTotal and MemAvailable in MB."
  [text]
  (let [kb (fn [k] (some-> (re-find (re-pattern (str "(?m)^" k ":\\s+(\\d+) kB")) text) second parse-long))]
    {:total (quot (or (kb "MemTotal") 0) 1024) :available (quot (or (kb "MemAvailable") 0) 1024)}))

(defn users
  "uid -> name from /etc/passwd text."
  [text]
  (into {} (for [line (str/split-lines text)
                 :let [[name _ uid] (str/split line #":")]
                 :when (and uid (re-matches #"\d+" uid))]
             [(parse-long uid) name])))

(defn proc-entry
  "One process from its /proc cmdline (NUL-separated) and status text."
  [pid cmdline status]
  (when (and cmdline status (not (str/blank? cmdline)))
    {:pid pid
     :uid (some-> (re-find #"(?m)^Uid:\s+(\d+)" status) second parse-long)
     :argv (str/split cmdline #"\x00")}))

(defn processes [proc]
  (vec (for [d (fs/list-dir proc)
             :let [pid (parse-long (str (fs/file-name d)))]
             :when pid
             :let [e (proc-entry pid (slurp-opt (fs/path d "cmdline")) (slurp-opt (fs/path d "status")))]
             :when e]
         e)))

(defn- prog [argv] (str (fs/file-name (first argv))))

(defn daemon? [{:keys [argv]}]
  (and (= "guix-daemon" (prog argv)) (some #{"--build-users-group"} argv) true))

(defn services
  "Which of the builder's own services have a process."
  [procs]
  {"guix-daemon" (boolean (some daemon? procs))
   "guix-publish" (boolean (some (fn [{:keys [argv]}] (some #(re-find #"/bin/guix$" %) argv)
                                     (some #{"publish"} argv)) procs))
   "bazel-cache" (boolean (some #(= "bazel-remote" (prog (:argv %))) procs))
   "tailscaled" (boolean (some #(= "tailscaled" (prog (:argv %))) procs))})

(defn sessions
  "guix-daemon client sessions by the client's owner: offload (the laptop),
  prebuild or other. A session child writes its client's pid over argv[1]."
  [procs uid->name]
  (let [by-pid (into {} (map (juxt :pid identity)) procs)
        kinds (for [{:keys [argv]} procs
                    :when (and (= "guix-daemon" (prog argv)) (re-matches #"\d+" (str (second argv))))
                    :let [owner (some-> (by-pid (parse-long (second argv))) :uid uid->name)]]
                (case owner "offload" :offload "prebuild" :prebuild :other))]
    (merge {:offload 0 :prebuild 0 :other 0} (frequencies kinds))))

(defn builders
  "Builds running now: build users (guixbuilderNN) with a process."
  [procs uid->name]
  (count (into #{} (comp (map :uid) (filter #(some-> (uid->name %) (str/starts-with? "guixbuilder")))) procs)))

(defn drv-name
  "The derivation's name from its log file (HASH-NAME.drv[.gz|.bz2])."
  [file]
  (second (re-matches #"[0-9a-df-np-sv-z]{30}-(.+)\.drv(?:\.gz|\.bz2)?" file)))

(defn drv-logs
  "[name mtime-ms] of every build log, newest first."
  [dir]
  (->> (when (fs/directory? dir) (fs/list-dir dir))
       (mapcat #(when (fs/directory? %) (fs/list-dir %)))
       (keep (fn [f] (when-let [n (drv-name (str (fs/file-name f)))]
                       [n (.toMillis (fs/last-modified-time f))])))
       (sort-by (comp - second))
       vec))

(defn pins
  "The checkouts (name, commit) of a checkouts.lock text."
  [text]
  (vec (for [[_ name commit] (re-seq #"\(checkout \(name \"([^\"]+)\"\) \(commit \"([0-9a-f]+)\"\)" (or text ""))]
         {:name name :commit commit})))

(defn ci-status [text]
  (let [s (when text (try (edn/read-string text) (catch Exception _ nil)))]
    (if-not (map? s)
      {:state "none"}
      {:state (case (:state s) :ok "ok" :running "running" :failed "failed" "none")
       :rev (:rev s) :config (:config s) :passed (:passed s) :failed (:failed s)
       :failed_targets (:failed-targets s) :duration_s (:duration-s s)
       :started (:started s) :finished (:finished s)})))

(defn prebuild-status [text]
  (let [s (when text (try (edn/read-string text) (catch Exception _ nil)))]
    (if-not (map? s)
      {:state "none"}
      {:state (case (:state s) :ok "ok" :running "running" :failed "failed" "none")
       :rev (:rev s) :started (:started s) :finished (:finished s)
       ;; the end says which derivation failed
       :error (some-> (:error s) (#(subs % (max 0 (- (count %) 300)))))})))

(defn project
  "A checkout the builder builds: its newest build log and whether the failing
  prebuild names its derivation."
  [{:keys [name commit]} logs prebuild now-ms]
  (let [mine (re-pattern (str (java.util.regex.Pattern/quote name) "-\\d.*"))
        newest (some (fn [[n t]] (when (re-matches mine n) t)) logs)]
    {:name name :commit (subs commit 0 (min 12 (count commit)))
     :log_age_s (if newest (max 0 (quot (- now-ms newest) 1000)) -1)
     :named_in_error (boolean (and (= "failed" (:state prebuild))
                                   (re-find (re-pattern (str "/[0-9a-z]{32}-" (java.util.regex.Pattern/quote name) "-\\d[^/]*\\.drv"))
                                            (str (:error prebuild)))))}))

;; --- the facts

(defn status
  ([] (status default-paths (System/currentTimeMillis)))
  ([{:keys [proc passwd drvs prebuild store]} now-ms]
   (let [procs (processes proc)
         uid->name (users (or (slurp-opt passwd) ""))
         logs (drv-logs drvs)
         pre (prebuild-status (slurp-opt (fs/path prebuild "status.edn")))
         store-f (fs/file store)
         mb (fn [bytes] (quot bytes (* 1024 1024)))]
     {:host (str/trim (or (slurp-opt (fs/path proc "sys/kernel/hostname")) ""))
      :now (quot now-ms 1000)
      :uptime_s (uptime-s (or (slurp-opt (fs/path proc "uptime")) "0"))
      :cores (.availableProcessors (Runtime/getRuntime))
      :load (loadavg (or (slurp-opt (fs/path proc "loadavg")) "0 0 0"))
      :mem_mb (meminfo (or (slurp-opt (fs/path proc "meminfo")) ""))
      :store_mb {:free (mb (.getUsableSpace store-f)) :size (mb (.getTotalSpace store-f))}
      :services (services procs)
      :sessions (sessions procs uid->name)
      :builders (builders procs uid->name)
      :recent (vec (for [[n t] (take 12 logs)] {:name n :age_s (max 0 (quot (- now-ms t) 1000))}))
      :prebuild pre
      :ci (ci-status (slurp-opt (fs/path prebuild "ci" "last-run.edn")))
      :projects (mapv #(project % logs pre now-ms)
                      (pins (slurp-opt (fs/path prebuild "live-checkouts.lock"))))})))

;; --- the server

(defn handler
  "Ring handler: the page, the facts (cached ttl-ms), else 404."
  [page facts ttl-ms]
  (let [cache (atom nil)]
    (fn [{:keys [uri request-method]}]
      (cond
        (not= :get request-method) {:status 405 :body "GET only\n"}
        (#{"/" "/index.html"} uri)
        {:status 200 :headers {"Content-Type" "text/html; charset=utf-8" "Cache-Control" "no-cache"}
         :body (slurp page)}
        (= "/status.json" uri)
        (let [now (System/currentTimeMillis)
              [at body] (or (let [[at _ :as c] @cache] (when (and at (< (- now at) ttl-ms)) c))
                            (reset! cache [now (json/generate-string (facts))]))]
          {:status 200 :headers {"Content-Type" "application/json" "Cache-Control" "no-store"} :body body})
        :else {:status 404 :body "not found\n"}))))

(defn serve! [{:keys [port page facts]}]
  (http/run-server (handler page (or facts status) 5000) {:ip "127.0.0.1" :port port}))

(when (= *file* (System/getProperty "babashka.file"))
  (let [[cmd & args] *command-line-args*
        opt (fn [k d] (or (second (drop-while #(not= k %) args)) d))]
    (case cmd
      "json" (println (json/generate-string (status) {:pretty true}))
      "serve" (let [port (parse-long (opt "--port" "8791"))]
                (serve! {:port port :page (opt "--page" (str here "/index.html"))})
                (println "builder-site: serving on 127.0.0.1:" port)
                @(promise))
      (do (println "usage: status.bb serve [--port 8791] [--page index.html] | status.bb json") (System/exit 2)))))
