#!/usr/bin/env snabb
;; Small desktop/bin scripts against stub programs first on PATH: each stub logs its argv
;; and answers from STUB_<NAME>[_<ARG1>]_{OUT,ERR,EXIT}. No real notify-send, bluetoothctl,
;; segel or root-helper is reached.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.edn :as edn] '[clojure.string :as str])

(def root (str (fs/canonicalize (fs/path (fs/parent (fs/real-path *file*)) "../../.."))))
(def tmp (str (fs/canonicalize (fs/create-temp-dir {:prefix "desktop-scripts-"}))))
(def stubs (str tmp "/bin"))
(def log (str tmp "/calls.edn"))
(def failures (atom 0))
(defn check [what ok] (println (if ok "ok  " "FAIL") what) (when-not ok (swap! failures inc)))

(def stub-src
  "#!/usr/bin/env snabb
(require '[clojure.string :as str])
(let [n (str (.getName (java.io.File. *file*)))
      k (str \"STUB_\" (str/upper-case (str/replace n \"-\" \"_\")))
      a (some-> (first *command-line-args*) str/upper-case (str/replace #\"[^A-Z0-9]\" \"_\"))
      env (fn [suffix] (or (when a (System/getenv (str k \"_\" a suffix))) (System/getenv (str k suffix))))]
  (spit (System/getenv \"STUB_LOG\") (str (pr-str (into [n] *command-line-args*)) \"\\n\") :append true)
  (some-> (env \"_OUT\") print) (flush)
  (some-> (env \"_ERR\") (#(binding [*out* *err*] (print %) (flush))))
  (System/exit (parse-long (or (env \"_EXIT\") \"0\"))))
")

(doseq [n ["notify-send" "bluetoothctl" "wpctl" "segel" "fake-oilfm"]]
  (let [f (str stubs "/" n)]
    (fs/create-dirs stubs) (spit f stub-src) (fs/set-posix-file-permissions f "rwxr-xr-x")))

(defn calls [] (if (fs/exists? log) (mapv edn/read-string (str/split-lines (slurp log))) []))
(defn run [script env & args]
  (fs/delete-if-exists log)
  (let [r (apply p/sh {:continue true :in ""
                       :extra-env (merge {"PATH" (str stubs ":" (System/getenv "PATH")) "STUB_LOG" log
                                          "XDG_STATE_HOME" (str tmp "/state")}
                                         env)}
                 "snabb" (str root "/desktop/bin/" script) args)]
    (assoc r :calls (calls))))

(try
  (let [r (run "notify-replace" {} "only-key")]
    (check "notify-replace without notify-send args prints usage and exits 2"
           (and (= 2 (:exit r)) (str/includes? (:err r) "usage") (empty? (:calls r)))))
  (let [a (run "notify-replace" {"STUB_NOTIFY_SEND_OUT" "41\n"} "k" "title" "body")
        b (run "notify-replace" {"STUB_NOTIFY_SEND_OUT" "41\n"} "k" "again")]
    (check "notify-replace sends, then replaces the notification it sent under the same key"
           (and (= [["notify-send" "-p" "title" "body"]] (:calls a))
                (= [["notify-send" "-p" "-r" "41" "again"]] (:calls b)))))

  (let [r (run "system-info" {"STUB_BLUETOOTHCTL_OUT" "Device x\n\tConnected: yes\n"
                                "STUB_WPCTL_OUT" "Volume: 0.40\n"})
        sent (some #(when (= "notify-send" (first %)) %) (:calls r))
        body (last sent)]
    (check "system-info shows AirPods, volume and date in one transient notification"
           (and (zero? (:exit r)) sent (some #{"--hint=boolean:transient:true"} sent)
                (str/includes? body "🎧 AirPods connected") (str/includes? body "🔊 40%")
                (str/includes? body "📅 ")
                (some #(= ["bluetoothctl" "info" "74:77:86:19:BA:5A"] %) (:calls r)))))
  (let [r (run "system-info" {"STUB_WPCTL_OUT" "Volume: 0.40 [MUTED]\n" "STUB_BLUETOOTHCTL_EXIT" "1"})]
    (check "system-info reports muted audio and a missing headset"
           (let [body (last (some #(when (= "notify-send" (first %)) %) (:calls r)))]
             (and body (str/includes? body "🔇 Audio muted") (not (str/includes? body "AirPods connected"))))))

  (let [ok (run "connect-airpods" {})
        bad (run "connect-airpods" {"STUB_BLUETOOTHCTL_CONNECT_EXIT" "1" "STUB_BLUETOOTHCTL_CONNECT_OUT" "Failed to connect"})
        off (run "connect-airpods" {"STUB_BLUETOOTHCTL_POWER_EXIT" "1" "STUB_BLUETOOTHCTL_POWER_ERR" "No default controller"})]
    (check "connect-airpods powers on, connects the AirPods and says so"
           (and (zero? (:exit ok))
                (= [["bluetoothctl" "power" "on"] ["bluetoothctl" "connect" "74:77:86:19:BA:5A"]
                    ["notify-send" "AirPods connected" ""]] (:calls ok))))
    (check "connect-airpods reports a failed connection with bluetoothctl's words and exits 1"
           (and (= 1 (:exit bad)) (= ["notify-send" "AirPods connection failed" "Failed to connect"] (last (:calls bad)))))
    (check "connect-airpods stops when Bluetooth will not power on"
           (and (= 1 (:exit off)) (= 2 (count (:calls off)))
                (= ["notify-send" "Bluetooth could not be enabled" "No default controller"] (last (:calls off))))))

  (let [ok (run "custom-launcher" {})
        bad (run "custom-launcher" {"STUB_SEGEL_EXIT" "3" "STUB_SEGEL_ERR" "segel: no socket"})]
    (check "custom-launcher asks segel to open the apps"
           (and (zero? (:exit ok)) (= [["segel" "ctl" "(user.config/open-apps!)"]] (:calls ok))))
    (check "custom-launcher passes segel's failure on"
           (and (= 3 (:exit bad)) (str/includes? (:err bad) "segel: no socket"))))

  (let [missing (run "oilfm" {"OILFM" (str tmp "/oilfm")})
        built (do (fs/create-dirs (str tmp "/oilfm/target/release"))
                  (fs/copy (str stubs "/fake-oilfm") (str tmp "/oilfm/target/release/oilfm"))
                  (run "oilfm" {"OILFM" (str tmp "/oilfm")} "--dir" "/x"))]
    (check "oilfm says how to build it when it is missing"
           (and (= 1 (:exit missing)) (str/includes? (:err missing) "make build NAME=oilfm")
                (= "notify-send" (ffirst (:calls missing)))))
    (check "oilfm runs the built binary with its arguments"
           (and (zero? (:exit built)) (= [["oilfm" "--dir" "/x"]] (:calls built)))))

  (let [env {"PI_CODING_AGENT_DIR" (str tmp "/no-agent")}
        bridge (run "claude-bridge-cli" env)
        claude (run "claude" env)]
    (check "claude-bridge-cli explains a missing pi-claude-bridge install"
           (and (= 1 (:exit bridge)) (str/includes? (:err bridge) "install pi-claude-bridge")))
    (check "claude runs through claude-bridge-cli"
           (and (= 1 (:exit claude)) (str/includes? (:err claude) "claude-bridge-cli:"))))

  (let [rh (str tmp "/root-helper")
        none (run "dmabuf-snapshot" {"ROOT_HELPER_RUN" rh})
        _ (fs/create-dirs (str rh "/requests")) _ (fs/create-dirs (str rh "/out"))
        server (future (loop [n 0]
                         (if (fs/exists? (str rh "/requests/dmabuf-snapshot"))
                           (spit (str rh "/out/dmabuf-snapshot.txt") "bufinfo\n")
                           (when (< n 200) (Thread/sleep 25) (recur (inc n))))))
        served (run "dmabuf-snapshot" {"ROOT_HELPER_RUN" rh})]
    @server
    (check "dmabuf-snapshot names root-helper when its request dir is missing"
           (and (= 1 (:exit none)) (str/includes? (:err none) "root-helper service")))
    (check "dmabuf-snapshot files a request and prints the new snapshot"
           (and (zero? (:exit served)) (= "bufinfo\n" (:out served)))))
  (finally (fs/delete-tree tmp)))

(System/exit (if (zero? @failures) 0 1))
