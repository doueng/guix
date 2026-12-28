#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.string :as str])
(import '[java.net StandardProtocolFamily UnixDomainSocketAddress]
        '[java.nio.channels Channels ServerSocketChannel])

(def root (str (fs/canonicalize (fs/path (fs/parent (fs/real-path *file*)) "../../.."))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[test-env :as te])

(def kaj-bin (or (System/getenv "KAJ_BIN") (some-> (fs/which "kaj") str)))
(when-not kaj-bin (println "FAIL needs kaj on PATH") (System/exit 2))
(def uid (str/trim (:out (p/sh "id" "-u"))))
(def failures (atom 0))
(defn check [what ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") what (when (and detail (not ok)) (str ": " (pr-str detail))))))

(def save-program
  (delay
    (let [{:keys [exit out err]}
          (p/sh "guix" "build" "-L" (str root "/modules") "-e"
                (str "(begin (use-modules (guix gexp) (engstrand features terminal-mux))
  (program-file \"stop-kaj-servers\"
    #~(begin
        (define me (getpwuid (getuid)))
        (define installed (string-append (passwd:dir me) \"/.guix-home/profile/bin/kaj\"))
        (define* (spawn-command command #:key user (environment-variables '()))
          (unless (equal? user (passwd:name me)) (error \"wrong user\" user))
          (apply system* \"env\"
                 (append environment-variables
                         (map (lambda (a) (if (equal? a installed) \"kaj\" a)) command))))
        (define (kill pid signal) (system* \"kill\" (number->string pid)))
        (define (sleep s) (usleep (inexact->exact (round (* s 1000000)))))
        (#$stop-kaj-servers (cadr (command-line))))))"))]
      (when-not (zero? exit) (println "FAIL cannot build stop-kaj-servers" err) (System/exit 1))
      (str/trim out))))

(defn alive? [pid] (fs/exists? (str "/proc/" pid)))

(defn script! [path & lines]
  (spit path (str "#!/bin/sh\n" (str/join "\n" lines) "\n"))
  (fs/set-posix-file-permissions path "rwx------"))

(defn install-kaj!
  "Put a kaj on the scratch PATH that logs its arguments, and a kill that logs its own. QUIT
  says how the server takes `ctl quit`: :knows ends it with an ok reply, :unknown answers as
  a kaj without the command does. RELOAD-REFUSED answers `kaj reload` as a build with
  another state layout does. Everything else goes to the real kaj."
  [bin calls pid quit & [reload-refused]]
  (let [real-kill (str (some #(let [f (str % "/kill")] (when (and (not= % bin) (fs/executable? f)) f)) (fs/exec-paths)))]
    (script! (str bin "/kaj")
             (str "echo \"kaj $*\" >> " calls)
             (when reload-refused "[ \"$*\" = reload ] && exit 2")
             (str "if [ \"$*\" = 'ctl quit' ]; then "
                  (if (= quit :knows)
                    (str real-kill " " pid "; echo '{\"ok\":true}'")
                    "echo '{\"ok\":false,\"error\":\"unknown-command\"}'")
                  "; exit 0; fi")
             (str "exec " kaj-bin " \"$@\""))
    (script! (str bin "/kill") (str "echo \"kill $*\" >> " calls) (str "exec " real-kill " \"$@\""))))

(defn asked
  "The quit requests and signals in CALLS, in order."
  [calls]
  (filterv #(re-find #"^(kaj ctl|kill)" %) (if (fs/exists? calls) (str/split-lines (slurp calls)) [])))

(defn with-server
  "Run (F ctx) with a kaj server and one extra tab in a fresh scratch dir laid out like
  /run/user, then end every kaj that dir's pid file named."
  [f]
  (let [scratch (te/scratch! "kajr")
        users (str (:root scratch) "/user")
        env (te/isolate (into {} (System/getenv)) {:runtime (str users "/" uid)})
        bin (str (:root scratch) "/bin")
        calls (str (:root scratch) "/calls")
        env (assoc env "HOME" (:root scratch) "PATH" (str bin ":" (get env "PATH")))
        runtime (get env "XDG_RUNTIME_DIR")
        _ (do (fs/create-dirs runtime) (fs/set-posix-file-permissions runtime "rwx------")
              (fs/create-dirs bin))
        ctl (fn [& args] (json/parse-string (:out (apply p/sh {:env env} kaj-bin args)) true))
        status (fn [] (try (let [s (ctl "status")] (when (:ok s) s)) (catch Exception _ nil)))
        pid-file (str runtime "/kaj/kaj.pid")
        server (p/process {:env env :out :discard :err :discard} kaj-bin "server")
        pid (str (.pid (:proc server)))]
    (try
      (install-kaj! bin calls pid :unknown)
      (te/eventually status)
      (ctl "ctl" "tab.new")
      (f {:env env :users users :bin bin :calls calls :runtime runtime :pid pid :pid-file pid-file :status status
          :checkpoint (str (:root scratch) "/.local/state/kaj/checkpoint.edn")
          :snabb (fn [& args] (apply p/sh {:env env :dir root} "snabb" args))})
      (finally
        (let [now (try (str/trim (slurp pid-file)) (catch Exception _ nil))]
          (when (and now (not= now pid) (= "kaj" (try (str/trim (slurp (str "/proc/" now "/comm"))) (catch Exception _ nil))))
            (p/sh "kill" now)
            (te/eventually #(not (alive? now)))))
        (te/stop! server)
        (te/cleanup! scratch)))))

@save-program
(doseq [[stop-name stop!] {"kaj-save" (fn [ctx] (p/sh {:env (:env ctx)} @save-program (:users ctx)))
                           "stop-kaj-server!" (fn [ctx] ((:snabb ctx) "-cp" "desktop/lib" "-e" "(require 'mux) (mux/stop-kaj-server!)"))}
        [pid-names quit] [[:server :knows] [:server :unknown] [:bystander :knows] [:dead :knows]
                          [:garbage :knows] [:missing :knows]]]
  (with-server
    (fn [{:keys [pid pid-file checkpoint bin calls] :as ctx}]
      (install-kaj! bin calls pid quit)
      (let [bystander (p/process {:out :discard} "sleep" "600")
            by-pid (str (.pid (:proc bystander)))]
        (try
          (case pid-names
            :server nil
            :bystander (spit pid-file by-pid)
            :dead (spit pid-file "4194303")
            :garbage (spit pid-file "-1 x")
            :missing (fs/delete pid-file))
          (fs/delete-if-exists checkpoint)
          (let [t0 (System/currentTimeMillis)
                r (stop! ctx)
                stopped? (not (alive? pid))]
            (check (str stop-name ", kaj.pid names " (name pid-names) ": exits cleanly within 10 s")
                   (and (zero? (:exit r)) (< (- (System/currentTimeMillis) t0) 10000)) r)
            (check (str stop-name ", kaj.pid names " (name pid-names) ": the bystander lives") (alive? by-pid))
            (when-not (= :server pid-names)
              (check (str stop-name ", kaj.pid names " (name pid-names) ": nothing is asked or signalled")
                     (= [] (asked calls)) (asked calls)))
            (when (= :server pid-names)
              (check (str stop-name " ends the server and it wrote its checkpoint")
                     (and stopped? (fs/exists? checkpoint)) {:stopped? stopped?})
              (check (str stop-name (if (= quit :knows)
                                      " sends `ctl quit` and no signal"
                                      " sends `ctl quit`, then a signal, to a server without it"))
                     (= (cond-> ["kaj ctl quit"] (= quit :unknown) (conj (str "kill " pid))) (asked calls))
                     (asked calls))))
          (finally (te/stop! bystander)))))))

(defn restart! [ctx & extra] (apply (:snabb ctx) "desktop/bin/mux-terminal" "--restart" extra))
(defn tab-count [ctx] (count (:tabs ((:status ctx)))))

(defn with-toast-sock
  "Bind a temp SEGEL_SOCKET in (:runtime ctx) and record incoming IPC forms."
  [ctx f]
  (let [sock (str (:runtime ctx) "/segel-toast.sock")
        srv (doto (ServerSocketChannel/open StandardProtocolFamily/UNIX)
              (.bind (UnixDomainSocketAddress/of ^String sock)))
        forms (atom [])
        worker (future
                 (try
                   (loop []
                     (let [ch (.accept srv)
                           in (java.io.BufferedReader. (java.io.InputStreamReader. (Channels/newInputStream ch) "UTF-8"))
                           line (.readLine in)
                           out (Channels/newOutputStream ch)]
                       (when line (swap! forms conj (edn/read-string line)))
                       (.write out (.getBytes "1\n" "UTF-8"))
                       (.flush out)
                       (.close ch)
                       (recur)))
                   (catch Exception _ nil)))
        ctx' (assoc ctx :snabb (fn [& args] (apply p/sh {:env (assoc (:env ctx) "SEGEL_SOCKET" sock) :dir root} "snabb" args)))]
    (try
      (f ctx' forms)
      (finally
        (.close srv)
        (future-cancel worker)))))

(with-server
  (fn [{:keys [pid pid-file] :as ctx}]
    (with-toast-sock ctx
      (fn [ctx forms]
        (let [before (:tabs ((:status ctx))) r (restart! ctx "--notify")]
          (check "Kaj Restart on the running build keeps the server, its tabs and shells, and toasts"
                 (and (zero? (:exit r)) (alive? pid) (= pid (str/trim (slurp pid-file)))
                      (= (map :id before) (map :id (:tabs ((:status ctx)))))
                      (some #(and (= 'segel.main/notify! (first %))
                                  (= "Kaj" (second %))
                                  (str/includes? (str (nth % 2)) "current build"))
                            @forms))
                 {:r r :forms @forms}))))))

(with-server
  (fn [{:keys [pid bin calls] :as ctx}]
    (install-kaj! bin calls pid :unknown true)
    (with-toast-sock ctx
      (fn [ctx forms]
        (let [n (tab-count ctx) r (restart! ctx "--notify")]
          (check "when kaj reload refuses, the server quits, a new one has the tabs back, and it toasts"
                 (and (zero? (:exit r)) (not (alive? pid)) (= 2 n (tab-count ctx))
                      (some #(and (= 'segel.main/notify! (first %))
                                  (= "Kaj" (second %))
                                  (str/includes? (str (nth % 2)) "Restarted"))
                            @forms))
                 [n (tab-count ctx) r @forms]))))))

(with-server
  (fn [{:keys [pid runtime] :as ctx}]
    (fs/delete (str runtime "/kaj/kaj.sock"))
    (let [r (restart! ctx)]
      (check "a server that lost its socket quits, and a new one answers with the tabs back"
             (and (zero? (:exit r)) (not (alive? pid)) (= 2 (tab-count ctx))) [(tab-count ctx) r]))))

(println (if (zero? @failures) "kaj restart: all passed" (str "kaj restart: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
