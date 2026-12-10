(ns varv.popup-e2e
  "End to end: Cmd+I's popup (T298) on the hidden test display. The real
  launcher, desktop/bin/varv-popup, opens Ghostty on Tern's popup view against
  a controller in a temp root; wtype types as a person would.

    bb test:popup-e2e [--keep]

  Steps: the popup opens with the box focused, in Insert state; what you
  type and send with C-n reaches the Router as [popup] text and the window
  closes, with no desktop notification (T382: only a failed send raises
  one); ESC in Normal state closes it and keeps the draft; the next popup
  opens with that draft, and RET in Normal state sends it and removes the
  draft. Then, under segel nested in the same display
  (T336), three Ghostty windows in a Rex tab group with the first focused:
  C-n from the popup leaves focus and the active tab on that first window, not
  on the last one mapped. Then Cmd+Shift+I's path (T353) under the same
  nested segel: varv-popup --shot pick, a drag through segel's injected
  pointer, the popup with the shot, C-n, and the Router's message naming a
  private PNG of the region that varv's Claude engine attaches; --shot screen
  and ESC send nothing and delete the shot. VARV_POPUP_E2E_EVIDENCE names a
  directory for a screenshot of the popup and the picture sent. Prints how long the window took to
  show and the box to take keys.

  segel: VARV_SEGEL, else segel on PATH, else the system's; without one that step
  is skipped."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.hermetic :as hermetic]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def ^:private inside-var "VARV_POPUP_E2E_ROOT")
(def ^:private varv-dir (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
;; guix's checkout, which holds the popup launcher.
(def ^:private repo hermetic/guix-dir)
(def ^:private display "varv-popup-e2e")
(def ^:private class "dev.engstrand.VarvPopup")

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

(defn- segel-bin []
  (or (System/getenv "VARV_SEGEL")
      (some-> (fs/which "segel") str)
      (let [v "/run/current-system/profile/bin/segel"] (when (fs/executable? v) v))))

(def ^:private probe-init
  "Tern's init.clj: every 100 ms its current buffer, mode and text to TERN_PROBE."
  (pr-str '(tern.api/every! :e2e/probe 100
             (fn []
               (spit (System/getenv "TERN_PROBE")
                     (pr-str {:current (:name (tern.core/current-buffer))
                              :buffers (mapv :name (tern.core/buffers))
                              :mode (tern.core/mode)
                              :text (tern.core/text 0 (tern.core/buf-len))}))))))

(def ^:private fake-notify
  "notify-send that records its arguments, one EDN line each, to NOTIFY_LOG."
  "#!/usr/bin/env bb\n(spit (System/getenv \"NOTIFY_LOG\") (str (pr-str (vec *command-line-args*)) \"\\n\") :append true)\n")

(defn- controller!
  "A controller on ROOT with the Router registered: {:state :stop}."
  [root]
  (let [dir (str (fs/path root ".local" "share" "varv" "super"))
        c ((requiring-resolve 'varv.super/start!)
           {:dir dir :conversations (str (fs/path root ".local" "share" "varv" "conversations")) :scan-ms 50
            :launch {:workspace! (fn [_ w] (str (fs/create-dirs (fs/path root "ws" (str (:thread w))))))
                     :open! (constantly "buf") :land! (fn [_] {:landed nil}) :retire! (constantly nil) :release! (constantly nil)}})
        r ((requiring-resolve 'varv.super.client/call!) dir {:command :register-router! :args {:conversation "router"}})]
    (when (:error r) (throw (ex-info (pr-str r) r)))
    {:state (:state c) :stop #((requiring-resolve 'varv.super/stop!) c)}))

(defn- step [results what f]
  (let [t0 (System/currentTimeMillis)
        r (try (f) {:ok true} (catch Throwable e {:ok false :error (ex-message e)}))]
    (println (if (:ok r) "ok  " "FAIL") what (str "(" (- (System/currentTimeMillis) t0) " ms)"))
    (when-not (:ok r) (println (:error r)))
    (swap! results conj (assoc r :step what))))

(defn- with-nested-segel
  "Call F with segel --nested running inside the test display:
  {:ctl :in-display :client-env :type! :windows :popup-id :procs}, then stop
  what it started."
  [{:keys [segel root envs]} f]
  (let [sock (str (fs/path root "segel.sock"))
        ctl (fn [expr]
              (let [r (p/shell {:out :string :err :string :continue true :extra-env {"SEGEL_SOCKET" sock}} segel "ctl" expr)]
                (when (zero? (:exit r)) (try (edn/read-string (:out r)) (catch Exception _ nil)))))
        in-display (fn [extra cmd]
                     (apply p/process {:out :discard :err :discard}
                            "test-display" "--name" display "exec" "--" "env"
                            (concat envs extra cmd)))
        segel-env [(str "SEGEL_LISTEN_SOCKET=" sock) (str "SEGEL_SOCKET=" sock) "SEGEL_NO_AUTOSTART=1"
                   (str "RODER_SOCKET=" (fs/path root "roder.sock"))]
        v (in-display segel-env [segel "--nested"])
        procs (atom [v])]
    (try
      (until "segel's Wayland socket" #(string? (ctl "(System/getenv \"WAYLAND_DISPLAY\")")) :ms 20000)
      (let [wl (str "WAYLAND_DISPLAY=" (ctl "(System/getenv \"WAYLAND_DISPLAY\")"))
            client-env (conj segel-env wl)
            ;; Keys go to segel's own virtual keyboard: through sway they reach
            ;; nested segel under sway's keymap, which segel does not take. A
            ;; trailing Shift tap, since a run's last key can be lost too.
            type! (fn [& args] (apply td "exec" "--" "env" wl "wtype" "-k" "Shift_L" (concat args ["-k" "Shift_L"])))
            windows #(ctl "(mapv #(select-keys % [:id :class :title]) (segel.main/windows))")
            popup-id #(some (fn [w] (when (= class (:class w)) (:id w))) (windows))]
        (f {:ctl ctl :in-display in-display :client-env client-env :type! type! :windows windows :popup-id popup-id :procs procs}))
      (finally
        (doseq [pr (reverse @procs)] (p/destroy-tree pr))))))

(defn- segel-focus!
  "segel --nested inside the test display, three Ghostty windows A B C made a
  Rex tab group with A active and focused, then the popup: what is focused and
  the tab group after C-n must equal what they were before it opened."
  [{:keys [segel root said read-probe] :as opts}]
  (with-nested-segel opts
    (fn [{:keys [ctl in-display client-env type! windows popup-id procs]}]
      (let [id-of (fn [title] (some #(when (= title (:title %)) (:id %)) (windows)))
            seen #(ctl "(let [st @segel.main/wm] {:focused (:focused st) :tree (get-in st [:ws-trees (:active-ws st)])})")
            ids (vec (for [t ["popup-e2e-A" "popup-e2e-B" "popup-e2e-C"]]
                       (do (swap! procs conj (in-display client-env ["ghostty" "--gtk-single-instance=false" (str "--title=" t)
                                                                     "--class=dev.engstrand.PopupE2eTerm" "-e" "sleep" "600"]))
                           (until (str t " in segel") (fn [] (id-of t)) :ms 20000)
                           (id-of t))))
            [a] ids]
        (ctl (pr-str (list 'segel.main/reconcile-rex! {:tabs ids :active a :focus a})))
        (ctl (pr-str (list 'segel.main/focus! a)))
        (let [before (seen)]
          (when-not (= a (:focused before)) (throw (ex-info (str "A is not focused before the popup: " (pr-str before)) {})))
          (fs/delete-if-exists (fs/path root "probe.edn"))
          (let [pop (in-display client-env ["snabb" (str (fs/path repo "desktop" "bin" "varv-popup"))])]
            (swap! procs conj pop)
            (until "the popup in segel, focused" #(let [pid (popup-id)] (and pid (= pid (:focused (seen))))) :ms 20000)
            (until "Tern's popup box in Insert state"
                   #(let [r (read-probe)] (and (= "*varv popup*" (:current r)) (= :insert (:mode r))))
                   :ms 20000)
            (type! "-d" "10" "sent from over the first tab")
            (until "the box to hold the text" #(= "sent from over the first tab" (:text (read-probe))) :ms 5000)
            (type! "-M" "ctrl" "n" "-m" "ctrl")
            (until "[popup] sent from over the first tab in the Router's outbox" #(said "sent from over the first tab"))
            (until "the popup to close in segel" #(not (popup-id)) :ms 10000)
            (deref pop 5000 nil)
            (Thread/sleep 300)
            (let [after (seen)]
              (println (format "  segel %s: before %s, after %s" segel (pr-str before) (pr-str after)))
              (when-not (= before after)
                (throw (ex-info (str "focus or tab moved: before " (pr-str before) ", after " (pr-str after)) {}))))))))))

(defn- png-size
  "[width height] of the PNG at PATH, from its header, or nil when it is not one."
  [path]
  (let [b (fs/read-all-bytes path)
        u32 (fn [at] (reduce (fn [n i] (+ (* n 256) (bit-and 0xff (aget b (+ at i))))) 0 (range 4)))]
    (when (and (< 24 (alength b)) (= [0x89 0x50 0x4e 0x47] (map #(bit-and 0xff %) (take 4 b))))
      [(u32 16) (u32 20)])))

(defn- drag!
  "A left-button drag in nested segel from X,Y by DX,DY (layout px), on the
  cursor's signals as libinput feeds them: sway's seat pointer never reaches a
  nested segel."
  [ctl x y dx dy]
  (ctl (format "(segel.core/inject-pointer! %.1f %.1f)" (double x) (double y)))
  (Thread/sleep 100)
  (ctl "(segel.core/inject-button! 272 true)")
  (doseq [i (range 1 11)]
    (ctl (format "(segel.core/inject-pointer! %.1f %.1f)" (+ x (* i (/ dx 10.0))) (+ y (* i (/ dy 10.0)))))
    (Thread/sleep 40))
  (ctl "(segel.core/inject-button! 272 false)"))

(defn- segel-shot!
  "Cmd+Shift+I's path under segel --nested: varv-popup --shot pick puts slurp
  over the screen, a drag picks a region, grim takes it over segel's
  screencopy, the popup shows it above the box, and C-n sends the words with
  the picture: the Router's message names a private PNG of the region's size
  that varv's Claude engine attaches as an image. Then --shot screen and ESC:
  nothing is sent and the shot is deleted."
  [{:keys [root said read-probe state] :as opts}]
  (with-nested-segel opts
    (fn [{:keys [ctl in-display client-env type! windows popup-id procs]}]
      (let [shots (fs/path root ".local" "state" "varv" "screenshots")
            popup! (fn [mode]
                     (fs/delete-if-exists (fs/path root "probe.edn"))
                     (let [pop (in-display client-env ["sh" "-c" (str "exec snabb '" (fs/path repo "desktop" "bin" "varv-popup") "' --shot " mode
                                                                        " 2>>'" (fs/path root "popup-shot.log") "'")])]
                       (swap! procs conj pop)
                       pop))
            box-ready (fn []
                        (until "Tern's popup box in Insert state, under the shot (a Tern from before T353 shows no shot; set VARV_TERN)"
                               #(let [r (read-probe)]
                                  (and (= "*varv popup*" (:current r)) (= :insert (:mode r))
                                       (some #{"*varv popup shot*"} (:buffers r))))
                               :ms 20000))
            evidence (System/getenv "VARV_POPUP_E2E_EVIDENCE")]
        ;; Something to take a picture of.
        (swap! procs conj (in-display client-env ["ghostty" "--gtk-single-instance=false" "--title=popup-e2e-shot"
                                                  "--class=dev.engstrand.PopupE2eTerm" "-e" "sh" "-c" "for i in 1 2 3 4 5 6; do printf '\\033[41m%30s\\033[44m%30s\\033[0m\\n' ' ' ' '; done; echo picture me; sleep 600"]))
        (until "a window to take" #(some (fn [w] (= "popup-e2e-shot" (:title w))) (windows)) :ms 20000)
        (Thread/sleep 1000)
        (let [pop (popup! "pick")
              [_ _ scale] (ctl "(segel.core/output-size)")
              ;; A drag of W x H layout px is a picture of about (W+1) x (H+1) times the scale.
              [w h] [200 110]
              [ew eh] (map #(Math/round (* (double scale) (inc %))) [w h])]
          ;; slurp's layer surface is up once it is running; give it a frame.
          (until "slurp running" #(zero? (:exit (p/shell {:out :string :err :string :continue true} "pgrep" "-x" "slurp"))) :ms 10000)
          (Thread/sleep 700)
          (drag! ctl 4 4 w h)
          (until "the popup in segel (no popup: a segel without layer-shell surfaces, from before T353, leaves slurp waiting; build segel and set VARV_SEGEL)" popup-id :ms 20000)
          (box-ready)
          (Thread/sleep 2000)
          (when evidence
            (td "exec" "--" "grim" (str (fs/path evidence "popup-with-shot.png"))))
          (type! "-d" "10" "what is in this picture")
          (until "the box to hold the text" #(= "what is in this picture" (:text (read-probe))) :ms 5000)
          (type! "-M" "ctrl" "n" "-m" "ctrl")
          (until "[popup] with a picture in the Router's outbox" #(said "what is in this picture") :ms 10000)
          (until "the popup to close in segel" #(not (popup-id)) :ms 10000)
          (deref pop 5000 nil)
          (let [text (some #(when (str/starts-with? (str (:text %)) "[popup] what is in this picture") (:text %)) (vals (:outbox @state)))
                [path & more] ((requiring-resolve 'varv.inbox/image-paths) text)
                [pw ph :as size] (when path (png-size path))
                blocks ((requiring-resolve 'varv.claude/content) text)]
            (println "  the Router got:" (pr-str text))
            (println "  the picture:" path size (when path (fs/posix->str (fs/posix-file-permissions path))))
            (when (and evidence path) (fs/copy path (fs/path evidence "the-sent-picture.png") {:replace-existing true}))
            (when-not (and path (empty? more)) (throw (ex-info "the Router's message names no one picture" {:text text})))
            (when-not (str/starts-with? path (str shots "/")) (throw (ex-info "the picture is not in varv's state directory" {:path path})))
            (when-not size (throw (ex-info "the picture is not a PNG" {:path path})))
            (when-not (and (<= (Math/abs (- pw ew)) 3) (<= (Math/abs (- ph eh)) 3))
              (throw (ex-info (str "the picture is " pw "x" ph ", not the " ew "x" eh " of the region dragged") {})))
            (when-not (= "rw-------" (fs/posix->str (fs/posix-file-permissions path)))
              (throw (ex-info "the picture is readable by others" {:path path})))
            (when-not (= "image/png" (get-in (second blocks) [:source :media_type]))
              (throw (ex-info "varv's Claude engine does not attach the picture" {:blocks (map :type blocks)})))))
        (let [before (set (map str (fs/glob shots "*.png")))
              sent (count (:outbox @state))
              pop (popup! "screen")]
          (until "the popup in segel" popup-id :ms 20000)
          (box-ready)
          (let [shot (first (remove before (map str (fs/glob shots "*.png"))))]
            (when-not shot (throw (ex-info "--shot screen took no picture" {})))
            (type! "-k" "Escape")
            (until "Normal state" #(= :normal (:mode (read-probe))))
            (type! "-k" "Escape")
            (until "the popup to close in segel" #(not (popup-id)) :ms 10000)
            (deref pop 5000 nil)
            (when (fs/exists? shot) (throw (ex-info "ESC kept the screenshot" {:shot shot})))
            (when (not= sent (count (:outbox @state))) (throw (ex-info "ESC sent something" {})))))))))

(defn- run! [root]
  (let [results (atom [])
        {:keys [state stop]} (controller! root)
        probe (str (fs/path root "probe.edn"))
        notify-log (str (fs/path root "notify.log"))
        bin (str (fs/create-dirs (fs/path root "bin")))
        draft (fs/path root ".local" "state" "varv" "popup-draft.md")
        init (fs/path root ".config" "tern" "init.clj")
        ;; Set and unset over the display's own environment, so WAYLAND_DISPLAY
        ;; and SWAYSOCK stay the hidden display's: never the person's screen.
        env (merge (hermetic/dirs root)
                   (select-keys (System/getenv) ["VARV_SQLITE_LIB"])
                   {"VARV_POPUP_TERN" (System/getenv "VARV_TERN") "TERN_PROBE" probe "NOTIFY_LOG" notify-log
                    "TERN_VARV_SRC" (str (fs/path varv-dir "src")) "SHELL" "/bin/sh"
                    "PATH" (str bin ":" (System/getenv "PATH"))})
        unset (remove (set (keys (hermetic/env))) (keys (System/getenv)))
        envs (concat (mapcat #(vector "-u" %) (sort unset))
                     (for [[k v] (sort env) :when v] (str k "=" v)))
        read-probe #(when (fs/exists? probe) (try (edn/read-string (slurp probe)) (catch Exception _ nil)))
        ;; The words, before any picture's line.
        said (fn [text] (some #(= (str "[popup] " text) (first (str/split (str (:text %)) #"\n\n"))) (vals (:outbox @state))))
        ;; Each wtype run loses its first key in Ghostty, so it leads with a
        ;; Shift tap, which types nothing.
        type! (fn [& args] (apply td "exec" "--" "wtype" "-k" "Shift_L" args))
        open! (fn []
                (fs/delete-if-exists probe)
                (let [t0 (System/currentTimeMillis)
                      proc (apply p/process {:out :discard :err :discard}
                                  "test-display" "--name" display "exec" "--" "env"
                                  (concat envs ["snabb" (str (fs/path repo "desktop" "bin" "varv-popup"))]))]
                  (until "the popup's window" popup-window :ms 20000)
                  (let [shown (- (System/currentTimeMillis) t0)]
                    (until "Tern's popup box in Insert state"
                           #(let [r (read-probe)] (and (= "*varv popup*" (:current r)) (= :insert (:mode r))))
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
               ;; A notify-send started at the send has had time to log itself.
               (Thread/sleep 1000)
               (when (fs/exists? notify-log)
                 (throw (ex-info "a successful send raised a desktop notification" {:log (slurp notify-log)})))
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
      (if-let [segel (segel-bin)]
        (do (step results "under segel, C-n leaves focus and the active Rex tab on the window focused before the popup"
                  #(segel-focus! {:segel segel :root root :envs envs :said said :read-probe read-probe}))
            (step results "under segel, Cmd+Shift+I: a dragged region goes with the words to the Router as a private PNG its Claude engine attaches; ESC deletes the shot and sends nothing"
                  #(segel-shot! {:segel segel :root root :envs envs :said said :read-probe read-probe :state state})))
        (println "skip under segel: no segel binary (VARV_SEGEL, PATH or /run/current-system)"))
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
  (let [tern ((requiring-resolve 'varv.tern-e2e/tern-bin))]
    (when-not tern
      (binding [*out* *err*]
        (println "varv popup e2e: no Tern to test. Set VARV_TERN, put tern on PATH, or build it in ~/projects/tern."))
      (System/exit 2))
    (let [root (str (fs/create-temp-dir {:prefix "varv-popup-e2e"}))]
      (apply p/exec {:env (merge (hermetic/env) (hermetic/dirs root) {inside-var root "VARV_TERN" tern}
                                (select-keys (System/getenv) ["VARV_SEGEL" "VARV_POPUP_E2E_EVIDENCE"])
                                (let [sqlite (fs/path (System/getProperty "user.home") ".guix-home/profile/lib/libsqlite3.so.0")]
                                  (when (fs/exists? sqlite) {"VARV_SQLITE_LIB" (str sqlite)})))
                     :dir varv-dir}
             "snabb" "--config" (str (fs/path varv-dir "bb.edn")) (str "-Duser.home=" root)
             "-m" "varv.popup-e2e" args))))

(defn -main [& args]
  (if (System/getenv inside-var) (inside! args) (outside! args)))
