#!/usr/bin/env snabb
;; Closing the Cmd+I popup shows no screen but the popup and then the desktop
;; without it: no bare terminal, no block cursor. A real segel, Kaj and
;; Tern, isolated from the person's own, with every screen between recorded by
;; desktop/lib/frame_recorder.clj.
;; Usage: snabb desktop/build/varv-popup/exit-frames-e2e.bb [--keep]
;; SEGEL_BIN, KAJ_BIN and TERN_BIN pick the binaries, else those on PATH.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.edn :as edn] '[clojure.string :as str])

(def here (fs/parent (fs/absolutize *file*)))
(def root (str (fs/parent (fs/parent (fs/parent here)))))

(defn bin [var name]
  (or (some-> (or (not-empty (System/getenv var)) (fs/which name)) fs/real-path str)
      (do (println "exit-frames: no" name "on PATH; set" var) (System/exit 2))))

(def dir (str (fs/create-temp-dir {:prefix "exit-frames-"})))
(def out (str (fs/create-dirs (fs/path dir "out"))))
(def env
  (merge (apply dissoc (into {} (System/getenv))
                ["WAYLAND_DISPLAY" "SEGEL_SOCKET" "SGTG2_SOCKET" "KAJ_PANE" "KAJ_NATIVE_FD" "OSC7577_TOKEN"
                 "TERN_VT" "TERN_CELL_CURSOR" "XDG_STATE_HOME" "XDG_CONFIG_HOME"])
         {"HOME" (str (fs/create-dirs (fs/path dir "home"))) "XDG_RUNTIME_DIR" dir
          "RODER_SOCKET" (str dir "/roder.sock") "DBUS_SESSION_BUS_ADDRESS" (str "unix:path=" dir "/no-bus")
          "EXIT_OUT" out "EXIT_RECORDER" (str root "/desktop/lib/frame_recorder.clj")
          "TERN_VARV_SRC" (str root "/projects/varv/src")
          "KAJ_BIN" (bin "KAJ_BIN" "kaj") "TERN_BIN" (bin "TERN_BIN" "tern")}))

(defn report [{:keys [way frames strays]}]
  (println (if (seq strays) "FAIL" "ok  ") (name way) (str "exit: " (count frames) " screens, " (count strays) " of them neither before nor after"))
  (doseq [{:keys [at-ms lasted-ms path]} strays]
    (println (format "     at %.0f ms for %.0f ms: %s" at-ms lasted-ms path)))
  (empty? strays))

(let [r (p/shell {:out :string :err :string :continue true :env env :dir dir}
                 "timeout" "150" (bin "SEGEL_BIN" "segel") "--headless-eval"
                 (str "(load-file " (pr-str (str here "/exit_frames_scenario.clj")) ")"))
      facts (str out "/facts.edn")
      {:keys [exits error]} (if (fs/exists? facts)
                              (edn/read-string (slurp facts))
                              {:error (str "the scenario did not run: " (:out r) (:err r))})
      ok (and (not error) (= 2 (count exits)) (every? true? (mapv report exits)))]

  (when error (println "FAIL" error))
  (if (or (not ok) (some #{"--keep"} *command-line-args*))
    (println "screens kept in" out)
    (fs/delete-tree dir))
  (System/exit (if ok 0 1)))
