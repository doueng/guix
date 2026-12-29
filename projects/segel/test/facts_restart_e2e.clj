(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

;; Real-boundary integration test for segel restart & virke-facts checkpoint upgrades:
;; 1. Live segel restart restoring exclusively from virke-facts (restore.edn deleted).
;; 2. Upgrade restart from a legacy pre-orlsrunpopny FBBFLAT1 checkpoint in virke-facts.
;; 3. Graceful fallback to restore.edn when virke-facts holds a future/mismatched FBBFLAT2 ABI.
;; Uses isolated temp dirs, scratch factd, and headless segel; never touches live session.

(def failures (atom []))

(defn- gate! [ok? what]
  (println (if ok? "  ok  " "  FAIL") what)
  (when-not ok? (swap! failures conj what))
  ok?)

(defn- wait-line [stream pred timeout-ms]
  (let [rd (io/reader stream)
        lines (atom [])
        fut (future
              (loop []
                (when-let [line (.readLine rd)]
                  (swap! lines conj line)
                  (if-let [m (pred line)]
                    m
                    (recur)))))
        res (deref fut timeout-ms ::timeout)]
    {:result res :lines @lines}))

(defn- make-env [dir sock facts-dir facts-run]
  (-> (into {} (System/getenv))
      (dissoc "SEGEL_SOCKET" "WAYLAND_DISPLAY" "HYPRLAND_INSTANCE_SIGNATURE" "SWAYSOCK")
      (merge {"XDG_CONFIG_HOME" (str dir "/config")
              "XDG_STATE_HOME" (str dir "/state")
              "XDG_RUNTIME_DIR" dir
              "HOME" (str dir "/home")
              "DBUS_SESSION_BUS_ADDRESS" (str "unix:path=" dir "/no-bus")
              "SEGEL_NO_AUTOSTART" "1"
              "SEGEL_MODE" "test"
              "RODER_SOCKET" (str dir "/roder.sock")
              "SEGEL_LISTEN_SOCKET" sock
              "VIRKE_FACTS_DIR" facts-dir
              "VIRKE_FACTS_RUNTIME_DIR" facts-run})))

(defn- ctl [segel-bin env sock form]
  (let [r (p/shell {:env (assoc env "SEGEL_SOCKET" sock)
                    :out :string :err :string :continue true}
                   segel-bin "ctl" (pr-str form))]
    (try (edn/read-string (str/trim (:out r)))
         (catch Exception _ {:unreadable (:out r) :err (:err r) :exit (:exit r)}))))

(defn- start-segel [segel-bin env extra-env]
  (let [proc (p/process [segel-bin "--headless"]
                        {:env (merge env extra-env)
                         :out :discard})
        {:keys [result lines]}
        (wait-line (:err proc)
                   #(second (re-find #"WAYLAND_DISPLAY=(\S+)" %))
                   20000)]
    {:proc proc :wd (when (string? result) result) :err-lines lines}))

(defn- stop-segel [proc]
  (when (p/alive? proc)
    (p/destroy-tree proc)
    @proc))

(let [[segel-bin factd-bin] *command-line-args*]
  (when-not (and segel-bin factd-bin)
    (println "usage: facts_restart_e2e.clj <segel> <facts_daemon>")
    (System/exit 2))

  (let [dir (str (fs/create-temp-dir {:prefix "segel-facts-restart-"}))
        facts-dir (str dir "/facts")
        facts-run (str dir "/facts-run")
        sock (str dir "/segel.sock")
        restore-edn (str dir "/state/segel/restore.edn")
        env (make-env dir sock facts-dir facts-run)]
    (try
      (doseq [d [(str dir "/home") (str dir "/config/segel") (str dir "/state/segel") facts-dir facts-run]]
        (fs/create-dirs d))

      ;; ── Case 1: Live segel restart restores exclusively from virke-facts ────
      (println "== Case 1: segel restart restores from virke-facts (restore.edn deleted)")
      (let [daemon (p/process [factd-bin "serve"]
                              {:extra-env {"VIRKE_FACTS_DIR" facts-dir
                                           "VIRKE_FACTS_RUNTIME_DIR" facts-run}
                               :err :string})]
        (try
          (let [{:keys [result]} (wait-line (:out daemon) #(= "factd: ready" %) 20000)]
            (gate! (true? result) "scratch factd ready"))
          (let [{:keys [proc wd err-lines]} (start-segel segel-bin env {})]
            (try
              (gate! (some? wd) (str "initial headless segel started (" (or wd (str/join " | " err-lines)) ")"))
              (ctl segel-bin env sock '(segel.main/switch-workspace! 4))
              (gate! (= 4 (ctl segel-bin env sock '(segel.main/active-workspace))) "switched to workspace 4 before restart")
              (let [r (p/shell {:env (assoc env "SEGEL_SOCKET" sock) :out :string :err :string :continue true}
                               segel-bin "restart")
                    code (deref (future (:exit @proc)) 10000 :timeout)]
                (gate! (zero? (:exit r)) "segel restart ctl exited 0")
                (gate! (= 75 code) (str "segel exited 75 for restart (got " code ")")))
              (finally (stop-segel proc))))

          ;; Delete restore.edn so restoration MUST come from virke-facts
          (fs/delete-if-exists restore-edn)
          (gate! (not (fs/exists? restore-edn)) "restore.edn removed before restart")

          (let [{:keys [proc wd err-lines]} (start-segel segel-bin env {"SEGEL_RESTARTED" "upgrade"})]
            (try
              (gate! (some? wd) (str "restarted segel came up from virke-facts (" (or wd (str/join " | " err-lines)) ")"))
              (let [ws (ctl segel-bin env sock '(segel.main/active-workspace))]
                (gate! (= 4 ws) (str "workspace 4 restored from virke-facts (got " ws ")")))
              (finally (stop-segel proc))))
          (finally
            (p/destroy daemon)
            @daemon)))

      ;; ── Case 2: Upgrade from legacy FBBFLAT1 checkpoint in virke-facts ─────
      (println "== Case 2: segel upgrade from legacy FBBFLAT1 checkpoint in virke-facts")
      (let [v1-facts (str dir "/facts-v1")
            v1-blob (str dir "/legacy-v1.flat")
            env-v1 (assoc env "VIRKE_FACTS_DIR" v1-facts)]
        (fs/create-dirs v1-facts)
        (fs/delete-if-exists restore-edn)
        (let [w @(p/process [factd-bin "write-legacy-v1-checkpoint" v1-blob "6"] {})
              inj @(p/process [factd-bin "inject-flat" "desktop/session" "main" "segel" "checkpoint" v1-blob]
                              {:extra-env {"VIRKE_FACTS_DIR" v1-facts}})]
          (gate! (and (zero? (:exit w)) (zero? (:exit inj))) "injected legacy FBBFLAT1 checkpoint into virke-facts"))
        (let [{:keys [proc wd err-lines]} (start-segel segel-bin env-v1 {"SEGEL_RESTARTED" "upgrade"})]
          (try
            (gate! (some? wd) (str "segel booted cleanly with legacy FBBFLAT1 checkpoint (" (or wd (str/join " | " err-lines)) ")"))
            (let [ws (ctl segel-bin env-v1 sock '(segel.main/active-workspace))]
              (gate! (= 6 ws) (str "workspace 6 restored from legacy FBBFLAT1 checkpoint (got " ws ")")))
            (let [rules (ctl segel-bin env-v1 sock '(:restore @segel.main/wm))]
              (gate! (and (= 1 (count rules))
                          (= "legacy-app" (:class (first rules)))
                          (= 4 (:ws (first rules))))
                     (str "legacy FBBFLAT1 window restore rule preserved: " (pr-str rules))))
            (finally (stop-segel proc)))))

      ;; ── Case 3: Future incompatible FBBFLAT2 ABI falls back to restore.edn ─
      (println "== Case 3: incompatible FBBFLAT2 ABI in virke-facts falls back to restore.edn")
      (let [bad-facts (str dir "/facts-bad-abi")
            bad-blob (str dir "/bad-abi.flat")
            env-bad (assoc env "VIRKE_FACTS_DIR" bad-facts)]
        (fs/create-dirs bad-facts)
        ;; Write a valid FBBFLAT2 blob via snabb.flat, then corrupt its abi_hash (bytes 40..47)
        (snabb.flat/write bad-blob {:active-ws 9 :windows []})
        (let [bs (fs/read-all-bytes bad-blob)]
          (aset-byte bs 40 (unchecked-byte (bit-xor (aget bs 40) 0xff)))
          (fs/write-bytes bad-blob bs))
        (let [inj @(p/process [factd-bin "inject-flat" "desktop/session" "main" "segel" "checkpoint" bad-blob]
                              {:extra-env {"VIRKE_FACTS_DIR" bad-facts}})]
          (gate! (zero? (:exit inj)) "injected mismatched-ABI FBBFLAT2 checkpoint"))
        (spit restore-edn (pr-str {:active-ws 2 :windows [{:class "fallback-app" :title "ok" :ws 2 :floating false}]}))
        (let [{:keys [proc wd err-lines]} (start-segel segel-bin env-bad {"SEGEL_RESTARTED" "upgrade"})]
          (try
            (gate! (some? wd) (str "segel survived mismatched-ABI checkpoint without crashing (" (or wd (str/join " | " err-lines)) ")"))
            (let [ws (ctl segel-bin env-bad sock '(segel.main/active-workspace))]
              (gate! (= 2 ws) (str "cleanly fell back to restore.edn workspace 2 (got " ws ")")))
            (let [rules (ctl segel-bin env-bad sock '(:restore @segel.main/wm))]
              (gate! (= "fallback-app" (:class (first rules)))
                     (str "restore.edn fallback window rule loaded: " (pr-str rules))))
            (finally (stop-segel proc)))))

      (finally
        (fs/delete-tree dir))))

  (if (seq @failures)
    (do (println (count @failures) "failed:" (pr-str @failures))
        (System/exit 1))
    (println "all segel facts restart/upgrade checks passed")))
