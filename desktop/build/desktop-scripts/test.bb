#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.edn :as edn] '[clojure.string :as str])

(def root (str (fs/canonicalize (fs/path (fs/parent (fs/real-path *file*)) "../../.."))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[test-env :as te] '[voice-os :as vos])
(def tmp (str (fs/canonicalize (fs/create-temp-dir {:prefix "desktop-scripts-"}))))
(def stubs (str tmp "/bin"))
(def log (str tmp "/calls.edn"))
(def failures (atom 0))
(defn check [what ok] (println (if ok "ok  " "FAIL") what) (when-not ok (swap! failures inc)))

(def notify-stub
  "#!/usr/bin/env snabb
(spit (System/getenv \"STUB_LOG\") (str (pr-str (into [\"notify-send\"] *command-line-args*)) \"\\n\") :append true)
(some-> (System/getenv \"STUB_NOTIFY_SEND_OUT\") print) (flush)
")

(let [f (str stubs "/notify-send")]
  (fs/create-dirs stubs) (spit f notify-stub) (fs/set-posix-file-permissions f "rwxr-xr-x"))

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
    (check "notify-replace persists notification ID under XDG_STATE_HOME and passes -r on replace"
           (and (= [["notify-send" "-p" "title" "body"]] (:calls a))
                (= [["notify-send" "-p" "-r" "41" "again"]] (:calls b)))))

  (let [rh (str tmp "/root-helper")
        none (run "dmabuf-snapshot" {"ROOT_HELPER_RUN" rh})
        _ (fs/create-dirs (str rh "/requests")) _ (fs/create-dirs (str rh "/out"))
        server (future (when (te/eventually #(fs/exists? (str rh "/requests/dmabuf-snapshot")))
                         (spit (str rh "/out/dmabuf-snapshot.txt") "bufinfo\n")))
        served (run "dmabuf-snapshot" {"ROOT_HELPER_RUN" rh})]
    @server
    (check "dmabuf-snapshot names root-helper when its request dir is missing"
           (and (= 1 (:exit none)) (str/includes? (:err none) "root-helper service")))
    (check "dmabuf-snapshot files a request and prints the new snapshot"
           (and (zero? (:exit served)) (= "bufinfo\n" (:out served)))))

  ;; voice-os pure normalization, chunking, confirmation & volume-ducking invariants
  (let [cleaned (vos/spelled-out "See [docs](https://example.com/a/b) v1.2.3 ```sh\nrm -rf /\n``` Bearer secretToken12345 password=hunter2")]
    (check "voice-os spelled-out strips code/markdown/URLs, formats versions, redacts secrets"
           (and (str/includes? cleaned "docs")
                (str/includes? cleaned "1 point 2 point 3")
                (str/includes? cleaned "code block")
                (not (str/includes? cleaned "secretToken12345"))
                (not (str/includes? cleaned "hunter2"))
                (not (str/includes? cleaned "https://")))))
  (let [chunks (vos/prose-chunks (str/join " " (repeat 12 "Build finished cleanly without any warnings.")))]
    (check "voice-os prose-chunks emits short first chunk and bounds all chunks"
           (and (>= (count chunks) 3)
                (<= (count (first chunks)) 90)
                (every? #(<= (count %) 180) (rest chunks)))))
  (let [r1 (vos/route-utterance "please delete the staging database" {:now-ms 1000})
        r2 (vos/route-utterance "yes" {:pending (:pending r1) :now-ms 5000})
        r3 (vos/route-utterance "yes" {:pending (:pending r1) :now-ms 50000})
        r4 (vos/route-utterance "no" {:pending (:pending r1) :now-ms 4000})
        r5 (vos/route-utterance "circle the browser" {:now-ms 1000})
        r6 (vos/route-utterance "stop" {:now-ms 1000})]
    (check "voice-os route-utterance gates destructive commands with TTL and handles confirm/deny/hush/annotate"
           (and (= :confirm-needed (:action r1))
                (= :confirmed (:action r2))
                (= :varv (get-in r2 [:intent :action]))
                (= :varv (:action r3)) ;; expired confirmation falls through rather than confirming
                (= :cancelled (:action r4))
                (= :annotate (:action r5))
                (= :hush (:action r6)))))
  (check "voice-os parse-wpctl-volume and duck-target handle normal and muted sinks"
         (and (= {:volume 0.6 :muted false} (vos/parse-wpctl-volume "Volume: 0.60\n"))
              (= {:volume 0.4 :muted true} (vos/parse-wpctl-volume "Volume: 0.40 [MUTED]\n"))
              (< (Math/abs (- 0.15 (vos/duck-target 0.6))) 1e-6)))

  ;; voice-os thin boundary tests with stub eko/tala/varv/wpctl
  (let [vdir (str tmp "/voice-state")
        vlog (str tmp "/voice-calls.edn")
        mk-stub (fn [name body]
                  (let [f (str stubs "/" name)]
                    (spit f body)
                    (fs/set-posix-file-permissions f "rwxr-xr-x")
                    f))
        wpctl (mk-stub "wpctl"
                       "#!/usr/bin/env snabb
(spit (System/getenv \"VOICE_LOG\") (str (pr-str (into [\"wpctl\"] *command-line-args*)) \"\\n\") :append true)
(when (= \"get-volume\" (first *command-line-args*)) (println \"Volume: 0.80\"))
")
        eko (mk-stub "eko"
                     "#!/usr/bin/env snabb
(spit (System/getenv \"VOICE_LOG\") (str (pr-str (into [\"eko\"] *command-line-args*)) \"\\n\") :append true)
(when (= \"stop\" (second *command-line-args*)) (println (or (System/getenv \"STUB_EKO_TEXT\") \"check build status\")))
")
        tala (mk-stub "tala"
                      "#!/usr/bin/env snabb
(spit (System/getenv \"VOICE_LOG\") (str (pr-str (into [\"tala\"] *command-line-args*)) \"\\n\") :append true)
(when (System/getenv \"STUB_TALA_HOLD\") @(promise))
")
        varv (mk-stub "varv"
                      "#!/usr/bin/env snabb
(spit (System/getenv \"VOICE_LOG\") (str (pr-str (into [\"varv\"] *command-line-args*)) \"\\n\") :append true)
(println \"All green.\")
")
        venv {"VOICE_OS_STATE_DIR" vdir
              "VOICE_LOG" vlog
              "VOICE_OS_WPCTL" wpctl
              "VOICE_OS_EKO" eko
              "VOICE_OS_TALA" tala
              "VOICE_OS_VARV" varv
              "VOICE_OS_NOTIFY" (str stubs "/notify-send")}
        vcalls #(if (fs/exists? vlog) (mapv edn/read-string (str/split-lines (slurp vlog))) [])]
    (fs/delete-if-exists vlog)
    (let [s1 (run "voice-os" venv "start")
          s2 (run "voice-os" venv "stop")
          cs (vcalls)]
      (check "voice-os start/stop ducks and restores PipeWire volume and routes eko -> varv -> tala"
             (and (zero? (:exit s1))
                  (zero? (:exit s2))
                  (some #(= ["wpctl" "set-volume" "@DEFAULT_AUDIO_SINK@" "0.200"] %) cs)
                  (some #(= ["wpctl" "set-volume" "@DEFAULT_AUDIO_SINK@" "0.800"] %) cs)
                  (some #(= ["varv" "say" "check build status"] %) cs)
                  (some #(= ["tala" "--no-download" "All green."] %) cs))))
    (fs/delete-if-exists vlog)
    (let [d1 (run "voice-os" venv "ask" "delete" "production" "database" "password=topsecret123")
          cs1 (vcalls)
          d2 (run "voice-os" venv "ask" "yes")
          cs2 (vcalls)]
      (check "voice-os blocks destructive ask until spoken yes and redacts secrets from tala"
             (and (zero? (:exit d1))
                  (not-any? #(= "varv" (first %)) cs1)
                  (some #(and (= "tala" (first %)) (not (str/includes? (last %) "topsecret123"))) cs1)
                  (zero? (:exit d2))
                  (some #(= "varv" (first %)) cs2))))
    ;; Barge-in test: slow tala is terminated promptly by `voice-os hush`
    (let [slow (p/process {:extra-env (merge {"PATH" (str stubs ":" (System/getenv "PATH"))}
                                             venv {"STUB_TALA_HOLD" "1"})
                           :out :string :err :string}
                          "snabb" (str root "/desktop/bin/voice-os") "speak" "Long sentence for barge in test.")
          pid-f (str vdir "/speak.pid")]
      (te/eventually #(fs/exists? pid-f) 3000)
      (let [t0 (System/currentTimeMillis)
            h (run "voice-os" venv "hush")
            _ @slow
            dt (- (System/currentTimeMillis) t0)]
        (check "voice-os hush barges in and terminates active tala playback promptly"
               (and (zero? (:exit h)) (< dt 3000))))))
  (let [tsv (str tmp "/trail/decisions.tsv")
        bad (run "decisions-log" {} tsv "only-two")
        r1 (run "decisions-log" {"DECISIONS_LOG_TS" "2026-12-30T10:00:00Z"}
                tsv "frame" "=SUM(A1)" "why\twith\nbreak" "+cmd" "-ok")
        r2 (run "decisions-log" {"DECISIONS_LOG_TS" "2026-12-30T10:05:00Z"}
                "--start" tsv "agy-run-2")
        lines (str/split-lines (slurp tsv))]
    (check "decisions-log rejects bad arity with exit 2"
           (= 2 (:exit bad)))
    (check "decisions-log writes header, escapes formula-prefix and control whitespace, and marks --start boundaries"
           (and (zero? (:exit r1))
                (zero? (:exit r2))
                (= 3 (count lines))
                (= "ts\tphase\tdecision\twhy\tevidence\tresult" (nth lines 0))
                (= "2026-12-30T10:00:00Z\tframe\t'=SUM(A1)\twhy with break\t'+cmd\t'-ok" (nth lines 1))
                (str/starts-with? (nth lines 2) "2026-12-30T10:05:00Z\tstart\tnew run after prior rows 2026-12-30T10:00:00Z\t")
                (str/includes? (nth lines 2) "\tagy-run-2\topen"))))
  (let [hook-run (fn [payload]
                   (let [r (p/sh {:continue true :in payload} "snabb" (str root "/desktop/bin/block-sleep-hook"))]
                     (assoc r :json (try (cheshire.core/parse-string (:out r) true) (catch Exception _ nil)))))
        agy-deny (hook-run "{\"toolCall\":{\"name\":\"run_command\",\"args\":{\"CommandLine\":\"sleep 30\"}}}")
        agy-loop (hook-run "{\"toolCall\":{\"name\":\"run_command\",\"args\":{\"CommandLine\":\"while true; do ls; sleep 5; done\"}}}")
        agy-ok   (hook-run "{\"toolCall\":{\"name\":\"run_command\",\"args\":{\"CommandLine\":\"grep -rn sleep src/\"}}}")
        cc-block (hook-run "{\"tool_input\":{\"command\":\"sleep 10\"}}")
        cc-ok    (hook-run "{\"tool_input\":{\"command\":\"git status\"}}")
        bad-json (hook-run "not-json")]
    (check "block-sleep-hook denies bare sleep and sleep polling loops for Antigravity and Claude Code, allows grep/normal commands, and fails open on bad JSON"
           (and (= "deny" (get-in agy-deny [:json :decision]))
                (= "deny" (get-in agy-loop [:json :decision]))
                (= "allow" (get-in agy-ok [:json :decision]))
                (= "block" (get-in cc-block [:json :decision]))
                (= {} (:json cc-ok))
                (= {} (:json bad-json))
                (zero? (:exit bad-json)))))
  (finally (fs/delete-tree tmp)))

(System/exit (if (zero? @failures) 0 1))
