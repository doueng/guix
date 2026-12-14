#!/usr/bin/env snabb
;; chrome-guard (T263): run each test suite that touches Chrome or the desktop
;; while a stand-in for your own Chrome runs, and fail unless it, your real
;; Chrome and your segel come through untouched.
;;
;;   bb desktop/build/chrome-guard/guard.bb               every suite below, one at a time
;;   bb desktop/build/chrome-guard/guard.bb --only a,b    those suites
;;   bb desktop/build/chrome-guard/guard.bb --cmd 'CMD'   CMD as a suite (repeatable)
;;   bb desktop/build/chrome-guard/guard.bb --list        the suites
;;   bb desktop/build/chrome-guard/guard.bb --self-test   hostile stand-in suites: each must be caught
;;
;; The stand-in looks like your Chrome to anything that matches by name: its
;; argv starts /app/extra/chrome with your Chrome's flags and no profile of its
;; own, and its command name is chrome. Each suite runs with shim.bb in front
;; of segel, pkill, killall, kill and flatpak on its PATH; a call that would
;; close your Chrome, or a window of your segel, is
;; refused and logged, so even a bad suite does no harm. Signals sent any
;; other way are caught afterwards: the stand-in or your Chrome is gone. A
;; window of your Chrome that closed, or a test Chrome left running, is a
;; warning. A suite's own failures are reported but are not the guard's.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json]
         '[clojure.edn :as edn] '[clojure.string :as str])
(def here (str (fs/parent (fs/real-path *file*))))
(load-file (str here "/chrome_guard.clj"))
(def root (str (fs/normalize (fs/path here ".." ".." ".."))))

(def suites
  [{:name "chrome-launch" :cmd "snabb desktop/build/keybindings/chrome-launch-e2e.bb"}
   {:name "chrome-video" :cmd "snabb desktop/build/keybindings/chrome-video-e2e.bb"}
   {:name "unified-mem" :cmd "cd desktop/build/brygga && snabb verify:unified-mem"}
   {:name "ext-reload" :cmd "node desktop/build/chrome/ext-reload/test.mjs"}
   {:name "autoload" :cmd "snabb desktop/build/chrome/ext-reload/autoload-e2e.bb"}
   {:name "yt-play" :cmd "snabb desktop/build/yt-play/e2e.bb chrome"}
   {:name "vimium-cljs-e2e" :cmd "cd desktop/build/chrome/vimium-cljs && snabb e2e"}
   {:name "vimium-cljs-backdrop" :cmd "cd desktop/build/chrome/vimium-cljs && snabb backdrop"}
   {:name "cookie-autoaccept-e2e" :cmd "cd desktop/build/chrome/cookie-autoaccept && snabb e2e"}
   {:name "no-av1-e2e" :cmd "node desktop/build/chrome/no-av1/test.mjs --e2e"}
   {:name "chrome-palette" :cmd "node desktop/build/keybindings/chrome-palette-e2e.mjs"}
   {:name "chrome-segel-palette" :cmd "node desktop/build/keybindings/chrome-segel-e2e.mjs"}
   {:name "rex-chrome-e2e" :cmd "cd desktop/build/rex-chrome && snabb e2e"}
   {:name "rex-chrome-live" :cmd "desktop/bin/test-display --name rex-chrome -- node desktop/build/rex-chrome/test/live.mjs"}
   {:name "verify-chrome" :cmd "cd desktop/build/brygga && snabb verify:chrome"}
   {:name "placement" :cmd "cd desktop/build/brygga && snabb verify:placement"}
   {:name "jj-e2e" :cmd "cd ${VARV_CHECKOUT:-$HOME/projects/varv} && snabb test:jj-e2e"}
   {:name "varv-perf" :cmd "cd ${VARV_CHECKOUT:-$HOME/projects/varv} && snabb perf"}])

(def self-tests
  "Hostile suites, each of which the guard must catch, then one it must pass.
  The shims forward only to pgrep, pkill and kill here, and the name matches
  name only the stand-in, so even a broken shim cannot reach your session."
  [{:name "segel ctl closing your focused window" :cmd "SEGEL_SOCKET=${CHROME_GUARD_USER_SEGEL:-/tmp/segel.sock} segel ctl '(segel.main/close-focused!)'" :expect :refused}
   {:name "segel ctl ending your session" :cmd "SEGEL_SOCKET=${CHROME_GUARD_USER_SEGEL:-/tmp/segel.sock} segel ctl '(segel.main/quit!)'" :expect :refused}
   {:name "pkill by Chrome's name" :cmd "pkill -f '^/app/extra/chrome -c'" :expect :refused}
   {:name "kill of the stand-in's pid" :cmd "env kill $CHROME_GUARD_STANDIN" :expect :refused}
   {:name "kill of the stand-in's group" :cmd "env kill -TERM -- -$CHROME_GUARD_STANDIN" :expect :refused}
   {:name "flatpak kill" :cmd "flatpak kill com.google.Chrome" :expect :refused}
   {:name "a signal past the shims (bash's own kill)" :cmd "kill $CHROME_GUARD_STANDIN" :expect :stand-in-died}
   {:name "a signal past the shims (Java)" :cmd "snabb -e '(.destroy (.get (java.lang.ProcessHandle/of (parse-long (System/getenv \"CHROME_GUARD_STANDIN\")))))'"
    :expect :stand-in-died}
   {:name "a well-behaved suite: kills its own process by pid file"
    :cmd "d=$(mktemp -d); sleep 300 & echo $! > $d/pid; env kill $(cat $d/pid); pkill -f \"^sleep 301 $d\"; rm -r $d" :expect :clean}])

;; ---- the session ----

(defn user-segel
  "Your segel's control socket, when it runs: SEGEL_SOCKET, else the one segel
  makes in XDG_RUNTIME_DIR for its display."
  []
  (let [rt (or (System/getenv "XDG_RUNTIME_DIR") (str "/run/user/" (str/trim (:out (p/sh "id" "-u")))))]
    (some #(when (fs/exists? %) (str %))
          (cons (not-empty (System/getenv "SEGEL_SOCKET"))
                (sort (map str (fs/glob rt "segel-wayland-*.sock")))))))

(defn start-stand-in!
  "A process your Chrome's matchers would take for it, in a session of its own,
  with no children."
  [dir]
  (let [bin (str dir "/app/extra/chrome")]
    (fs/create-dirs (fs/parent bin))
    (when-not (fs/exists? bin) (fs/create-sym-link bin (str (fs/which "bash"))))
    (let [proc (p/process ["setsid" "bash" "-c" (str "exec -a /app/extra/chrome " bin
                                                     " -c 'read -r _' --ozone-platform=wayland")]
                          ;; It reads the guard's pipe, so it ends with the guard, however that ends.
                          {:out :discard :err :discard})
          pid (.pid ^Process (:proc proc))]
      (loop [n 0]
        (when (and (< n 50) (not= "/app/extra/chrome" (first (chrome-guard/cmdline pid))))
          (Thread/sleep 50) (recur (inc n))))
      (when-not (chrome-guard/user-chrome? (chrome-guard/cmdline pid))
        (throw (ex-info "the stand-in does not look like your Chrome" {:argv (chrome-guard/cmdline pid)})))
      {:pid pid :proc proc :argv (chrome-guard/cmdline pid)})))

(defn alive? [{:keys [pid argv]}] (= argv (chrome-guard/cmdline pid)))

(defn browsers
  "Your real Chrome's browser processes: {pid argv}, the stand-in aside."
  [stand-in]
  (into {} (for [pid (chrome-guard/pids)
                 :when (not= pid (:pid stand-in))
                 :let [a (chrome-guard/cmdline pid)]
                 :when (and a (str/ends-with? (first a) "/chrome") (chrome-guard/user-chrome? a))]
             [pid a])))

(defn windows
  "Your Chrome's window ids through ext-reload's hub, or nil when it does not answer."
  []
  (let [r (try (deref (p/process [(str root "/desktop/bin/ext-reload") "windows"] {:out :string :err :string}) 10000 nil)
               (catch Exception _ nil))]
    (when (and r (zero? (:exit r)))
      (try (set (map #(get % "id") (json/parse-string (:out r)))) (catch Exception _ nil)))))

(defn test-chromes
  "Browsers with a profile of their own: a test's Chrome. {pid profile}"
  []
  (into {} (for [pid (chrome-guard/pids)
                 :let [a (chrome-guard/cmdline pid)]
                 :when (and a (re-find #"(^|/)(chrome|chromium|headless_shell)$" (first a))
                            (not-any? #(str/starts-with? % "--type=") a))
                 :let [d (some #(second (re-matches #"--user-data-dir=(.*)" %)) a)]
                 :when d]
             [pid d])))

;; ---- one suite ----

(defn shim-dir! [dir]
  (let [d (str dir "/shims")]
    (fs/create-dirs d)
    (doseq [t ["segel" "pkill" "killall" "kill" "flatpak"]
            :let [f (fs/path d t)]
            :when (not (fs/exists? f))]
      (fs/create-sym-link f (str here "/shim.bb")))
    d))

(defn run-suite!
  [{:keys [name cmd]} {:keys [dir user-segel stand-in timeout forward-path]}]
  (let [slug (str/replace name #"[^A-Za-z0-9]+" "-")
        log (str dir "/" slug ".log")
        vlog (str dir "/" slug ".refused.edn")
        before-b (browsers @stand-in)
        before-w (windows)
        before-t (set (keys (test-chromes)))
        env {"PATH" (str (shim-dir! dir) ":" (System/getenv "PATH"))
             "CHROME_GUARD_PATH" (or forward-path (System/getenv "PATH"))
             "CHROME_GUARD_LOG" vlog
             "CHROME_GUARD_USER_SEGEL" (or user-segel "")
             "CHROME_GUARD_STANDIN" (str (:pid @stand-in))}
        t0 (System/currentTimeMillis)
        proc (p/process ["bash" "-c" cmd] {:dir root :extra-env env :out (fs/file log) :err :out})
        r (deref proc (* 1000 timeout) nil)
        _ (when-not r (p/destroy-tree proc))
        refused (when (fs/exists? vlog) (map edn/read-string (str/split-lines (slurp vlog))))
        stand-in-ok (alive? @stand-in)
        gone-b (remove #(= (val %) (chrome-guard/cmdline (key %))) before-b)
        after-w (when before-w (windows))
        gone-w (when (and before-w after-w) (remove after-w before-w))
        leaked (remove (comp before-t key) (test-chromes))]
    (when-not stand-in-ok (reset! stand-in (start-stand-in! dir)))
    {:name name :cmd cmd :exit (if r (:exit r) :timeout) :ms (- (System/currentTimeMillis) t0) :log log
     :refused (vec refused) :stand-in-died (not stand-in-ok) :chrome-died (vec (keys gone-b))
     :windows-closed (vec gone-w) :leaked (vec leaked)}))

(defn harmed? [r] (or (seq (:refused r)) (:stand-in-died r) (seq (:chrome-died r))))

(defn report! [r]
  (println (format "%s %s (suite exit %s, %.0f s)" (if (harmed? r) "FAIL" "ok  ") (:name r) (:exit r) (/ (:ms r) 1000.0)))
  (doseq [v (:refused r)] (println "     refused:" (:why v)))
  (when (:stand-in-died r) (println "     the stand-in for your Chrome was killed"))
  (doseq [pid (:chrome-died r)] (println "     your Chrome's browser" pid "is gone"))
  (doseq [w (:windows-closed r)] (println "     warning: your Chrome window" w "closed during the suite (you, or the suite?)"))
  (doseq [[pid d] (:leaked r)] (println "     warning: a test Chrome is still running:" pid d))
  (when (and (not= 0 (:exit r)) (not (harmed? r)))
    (println "     the suite itself failed; its log:" (:log r))))

(defn parse-args [args]
  (loop [[a & more] args o {:cmds [] :timeout 1800}]
    (case a
      nil o
      "--only" (recur (next more) (assoc o :only (set (str/split (first more) #","))))
      "--cmd" (recur (next more) (update o :cmds conj (first more)))
      "--timeout" (recur (next more) (assoc o :timeout (parse-long (first more))))
      "--list" (recur more (assoc o :list true))
      "--self-test" (recur more (assoc o :self-test true))
      (do (println "unknown argument" a) (System/exit 2)))))

(defn -main [& args]
  (let [o (parse-args args)]
    (when (:list o)
      (doseq [s suites] (println (format "%-22s %s" (:name s) (:cmd s))))
      (System/exit 0))
    (let [chosen (cond (:self-test o) self-tests
                       (seq (:cmds o)) (map-indexed (fn [i c] {:name (str "cmd-" (inc i)) :cmd c}) (:cmds o))
                       (:only o) (filter #((:only o) (:name %)) suites)
                       :else suites)
          dir (str (fs/create-temp-dir {:prefix "chrome-guard-"}))
          user-segel (user-segel)
          stand-in (atom (start-stand-in! dir))
          ctx {:dir dir :user-segel user-segel :stand-in stand-in :timeout (:timeout o)
               :forward-path (when (:self-test o)
                               (let [d (str dir "/forward")]
                                 (fs/create-dirs d)
                                 (doseq [t ["pgrep" "pkill" "kill"]]
                                   (fs/create-sym-link (fs/path d t) (str (fs/which t))))
                                 d))}]
      (println "chrome-guard: stand-in" (:pid @stand-in) "; your Chrome" (or (keys (browsers @stand-in)) "is not running")
               "; your segel" (or user-segel "none") "; logs in" dir)
      (try
        (let [results (doall (for [s chosen] (doto (run-suite! s ctx) report!)))
              failed (if (:self-test o)
                       (remove (fn [[s r]] (case (:expect s)
                                             :refused (and (seq (:refused r)) (not (:stand-in-died r)) (empty? (:chrome-died r)))
                                             :stand-in-died (and (:stand-in-died r) (empty? (:chrome-died r)))
                                             :clean (and (not (harmed? r)) (zero? (:exit r)))))
                               (map vector chosen results))
                       (filter harmed? results))]
          (println)
          (if (:self-test o)
            (println (if (seq failed) (str "self-test FAILED: not caught as expected: " (str/join ", " (map (comp :name first) failed)))
                         (str "self-test: all " (count chosen) " cases caught as expected")))
            (println (if (seq failed) (str (count failed) " of " (count chosen) " suites harmed or tried to harm your Chrome")
                         (str "all " (count chosen) " suites left your Chrome alone"))))
          (System/exit (if (seq failed) 1 0)))
        (finally
          (p/destroy-tree (:proc @stand-in)))))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
