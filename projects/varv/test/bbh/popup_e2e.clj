(ns bbh.popup-e2e
  "End to end: Cmd+I's popup (T298) on the hidden test display. The real
  launcher, desktop/bin/bbh-popup, opens Ghostty on Tern's popup view against
  a controller in a temp root; wtype types as a person would.

    bb test:popup-e2e [--keep]

  Steps: the popup opens with the box focused, in Insert state; what you
  type and send with C-n reaches the Router as [popup] text, a notification
  says so, and the window closes; ESC in Normal state closes it and keeps the
  draft; the next popup opens with that draft, and RET in Normal state sends
  it and removes the draft. Prints how long the window took to show and the
  box to take keys."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bbh.hermetic :as hermetic]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def ^:private inside-var "BBH_POPUP_E2E_ROOT")
(def ^:private bbh-dir (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def ^:private repo (str (fs/parent (fs/parent (fs/parent bbh-dir)))))
(def ^:private display "bbh-popup-e2e")
(def ^:private class "dev.engstrand.BbhPopup")

(defn- td [& xs]
  (apply p/shell {:out :string :err :string :continue true} "test-display" "--name" display xs))

(defn- until
  "Poll PRED every 100 ms for up to MS; throw naming WHAT when it never holds."
  [what pred & {:keys [ms] :or {ms 10000}}]
  (let [t0 (System/currentTimeMillis)]
    (loop []
      (cond (pred) true
            (> (- (System/currentTimeMillis) t0) ms) (throw (ex-info (str "timed out waiting for " what) {}))
            :else (do (Thread/sleep 100) (recur))))))

(defn- popup-window
  "The popup's node in the test display's sway tree, or nil."
  []
  (let [tree (json/parse-string (:out (td "exec" "--" "swaymsg" "-t" "get_tree")) true)]
    (->> (tree-seq map? #(concat (:nodes %) (:floating_nodes %)) tree)
         (some #(when (= class (:app_id %)) %)))))

(def ^:private probe-init
  "Tern's init.clj: every 100 ms its current buffer, mode and text to TERN_PROBE."
  (pr-str '(tern.api/every! :e2e/probe 100
             (fn []
               (spit (System/getenv "TERN_PROBE")
                     (pr-str {:current (:name (tern.core/current-buffer))
                              :mode (tern.core/mode)
                              :text (tern.core/text 0 (tern.core/buf-len))}))))))

(def ^:private fake-notify
  "notify-send that records its arguments, one EDN line each, to NOTIFY_LOG."
  "#!/usr/bin/env bb\n(spit (System/getenv \"NOTIFY_LOG\") (str (pr-str (vec *command-line-args*)) \"\\n\") :append true)\n")

(defn- controller!
  "A controller on ROOT with the Router registered: {:state :stop}."
  [root]
  (let [dir (str (fs/path root ".local" "share" "bbh" "super"))
        c ((requiring-resolve 'bbh.super/start!)
           {:dir dir :conversations (str (fs/path root ".local" "share" "bbh" "conversations")) :scan-ms 50
            :launch {:workspace! (fn [_ w] (str (fs/create-dirs (fs/path root "ws" (str (:thread w))))))
                     :open! (constantly "buf") :land! (fn [_] {:landed nil}) :retire! (constantly nil) :release! (constantly nil)}})
        r ((requiring-resolve 'bbh.super.client/call!) dir {:command :register-router! :args {:conversation "router"}})]
    (when (:error r) (throw (ex-info (pr-str r) r)))
    {:state (:state c) :stop #((requiring-resolve 'bbh.super/stop!) c)}))

(defn- step [results what f]
  (let [t0 (System/currentTimeMillis)
        r (try (f) {:ok true} (catch Throwable e {:ok false :error (ex-message e)}))]
    (println (if (:ok r) "ok  " "FAIL") what (str "(" (- (System/currentTimeMillis) t0) " ms)"))
    (when-not (:ok r) (println (:error r)))
    (swap! results conj (assoc r :step what))))

(defn- run! [root]
  (let [results (atom [])
        {:keys [state stop]} (controller! root)
        probe (str (fs/path root "probe.edn"))
        notify-log (str (fs/path root "notify.log"))
        bin (str (fs/create-dirs (fs/path root "bin")))
        draft (fs/path root ".local" "state" "bbh" "popup-draft.md")
        init (fs/path root ".config" "tern" "init.clj")
        ;; Set and unset over the display's own environment, so WAYLAND_DISPLAY
        ;; and SWAYSOCK stay the hidden display's: never the person's screen.
        env (merge (hermetic/dirs root)
                   (select-keys (System/getenv) ["BBH_SQLITE_LIB"])
                   {"BBH_POPUP_TERN" (System/getenv "BBH_TERN") "TERN_PROBE" probe "NOTIFY_LOG" notify-log
                    "TERN_BBH_SRC" (str (fs/path bbh-dir "src")) "SHELL" "/bin/sh"
                    "PATH" (str bin ":" (System/getenv "PATH"))})
        unset (remove (set (keys (hermetic/env))) (keys (System/getenv)))
        envs (concat (mapcat #(vector "-u" %) (sort unset))
                     (for [[k v] (sort env) :when v] (str k "=" v)))
        read-probe #(when (fs/exists? probe) (try (edn/read-string (slurp probe)) (catch Exception _ nil)))
        said (fn [text] (some #(= (str "[popup] " text) (:text %)) (vals (:outbox @state))))
        ;; Each wtype run loses its first key in Ghostty, so it leads with a
        ;; Shift tap, which types nothing.
        type! (fn [& args] (apply td "exec" "--" "wtype" "-k" "Shift_L" args))
        open! (fn []
                (fs/delete-if-exists probe)
                (let [t0 (System/currentTimeMillis)
                      proc (apply p/process {:out :discard :err :discard}
                                  "test-display" "--name" display "exec" "--" "env"
                                  (concat envs ["bb" (str (fs/path repo "desktop" "bin" "bbh-popup"))]))]
                  (until "the popup's window" popup-window :ms 20000)
                  (let [shown (- (System/currentTimeMillis) t0)]
                    (until "Tern's popup box in Insert state"
                           #(let [r (read-probe)] (and (= "*bbh popup*" (:current r)) (= :insert (:mode r))))
                           :ms 20000)
                    (let [ready (- (System/currentTimeMillis) t0)]
                      (println (format "  window shown after %d ms, box ready after %d ms" shown ready))
                      {:proc proc :shown shown :ready ready}))))
        type-into! (fn [text]
                     (type! "-d" "10" text)
                     (until (str "the box to hold " (pr-str text)) #(= text (:text (read-probe))) :ms 5000))
        closed! (fn [{:keys [proc]}]
                  (until "the popup to close" #(not (popup-window)) :ms 10000)
                  (deref proc 5000 nil))]
    (fs/create-dirs (fs/parent init))
    (spit (str init) probe-init)
    (spit (str (fs/path bin "notify-send")) fake-notify)
    (fs/set-posix-file-permissions (fs/path bin "notify-send") "rwxr-xr-x")
    (td "--size" "1400x900" "start")
    (try
      (step results "Cmd+I's popup opens focused on the box, and C-n sends it to the Router as [popup] and closes it"
            #(let [w (open!)]
               (when-not (:focused (popup-window)) (throw (ex-info "the popup is not focused" {})))
               (type-into! "hello from the popup larch")
               (type! "-M" "ctrl" "n" "-m" "ctrl")
               (until "[popup] hello from the popup larch in the Router's outbox" (fn [] (said "hello from the popup larch")))
               (closed! w)
               (until "a sent notification" (fn [] (and (fs/exists? notify-log) (str/includes? (slurp notify-log) "Sent to bbh"))) :ms 5000)
               (when (fs/exists? draft) (throw (ex-info "a sent message left a draft" {})))))
      (step results "ESC in Normal state closes the popup without sending and keeps the draft"
            #(let [w (open!)]
               (type-into! "a draft kept for later")
               (type! "-k" "Escape")
               (until "Normal state" (fn [] (= :normal (:mode (read-probe)))))
               (type! "-k" "Escape")
               (closed! w)
               (when (said "a draft kept for later") (throw (ex-info "ESC sent the draft" {})))
               (until "the draft on disk" (fn [] (and (fs/exists? draft) (= "a draft kept for later" (str/trim (slurp (str draft)))))) :ms 3000)))
      (step results "the next popup opens with the draft, and RET in Normal state sends it and removes the draft"
            #(let [w (open!)]
               (until "the draft in the box" (fn [] (= "a draft kept for later" (str/trim (str (:text (read-probe)))))))
               (type! "-k" "Escape")
               (until "Normal state" (fn [] (= :normal (:mode (read-probe)))))
               (type! "-k" "Return")
               (until "[popup] a draft kept for later in the Router's outbox" (fn [] (said "a draft kept for later")))
               (closed! w)
               (when (fs/exists? draft) (throw (ex-info "the sent draft stayed on disk" {})))))
      (finally (td "stop") (stop)))
    @results))

(defn- inside! [args]
  (let [root (System/getenv inside-var)
        results (run! root)
        failed (remove :ok results)]
    (println (count results) "steps," (count failed) "failed; root" root)
    (spit (str (fs/path root "results.edn")) (pr-str results))
    (when (and (empty? failed) (not (some #{"--keep"} args))) (fs/delete-tree root))
    (System/exit (if (empty? failed) 0 1))))

(defn- outside! [args]
  (let [tern ((requiring-resolve 'bbh.tern-e2e/tern-bin))]
    (when-not tern
      (binding [*out* *err*]
        (println "bbh popup e2e: no Tern to test. Set BBH_TERN, put tern on PATH, or build it in ~/projects/editor."))
      (System/exit 2))
    (let [root (str (fs/create-temp-dir {:prefix "bbh-popup-e2e"}))]
      (apply p/exec {:env (merge (hermetic/env) (hermetic/dirs root) {inside-var root "BBH_TERN" tern}
                                (let [sqlite (fs/path (System/getProperty "user.home") ".guix-home/profile/lib/libsqlite3.so.0")]
                                  (when (fs/exists? sqlite) {"BBH_SQLITE_LIB" (str sqlite)})))
                     :dir bbh-dir}
             "bb" "--config" (str (fs/path bbh-dir "bb.edn")) (str "-Duser.home=" root)
             "-m" "bbh.popup-e2e" args))))

(defn -main [& args]
  (if (System/getenv inside-var) (inside! args) (outside! args)))
