(ns varv.popup-e2e
  "End to end: Cmd+I's popup under a headless segel, which Kaj needs to
  draw. The real launcher, desktop/bin/varv-popup, has Kaj open Tern's popup
  view against a controller in a temp root; keys go in as evdev events, as a
  keyboard's do.

    bb test:popup-e2e [--keep]

  Steps: the popup opens with the box focused, in Insert state; what you
  type and send with C-n reaches the Router as [popup] text and the window
  closes, with no desktop notification (only a failed send raises
  one); ESC in Normal state closes it and keeps the draft; the next popup
  opens with that draft, and RET in Normal state sends it and removes the
  draft. Then three Kaj tabs with the first focused:
  C-n from the popup leaves focus and the active tab on that first window, not
  on the last one mapped. Then Cmd+Shift+I's path: varv-popup --shot pick, a drag through segel's injected
  pointer, the popup with the shot, C-n, and the Router's message naming a
  private PNG of the region that varv's Claude engine attaches; --shot screen
  and ESC send nothing and delete the shot. Last, varv-popup's exit codes, and
  when --warm stops. VARV_POPUP_E2E_EVIDENCE names a
  directory for a screenshot of the popup and the picture sent. Prints how long the window took to
  show and the box to take keys.

  segel: VARV_SEGEL, else segel on PATH, else the system's. Kaj: VARV_POPUP_KAJ,
  else kaj on PATH; it must know `kaj ctl window.new`."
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
(def ^:private launcher (str (fs/path repo "desktop" "bin" "varv-popup")))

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

(defn- segel-bin []
  (or (System/getenv "VARV_SEGEL")
      (some-> (fs/which "segel") str)
      (let [v "/run/current-system/profile/bin/segel"] (when (fs/executable? v) v))))

(defn- kaj-bin []
  (or (System/getenv "VARV_POPUP_KAJ") (some-> (fs/which "kaj") str)))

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

(defn- stop-kaj!
  "End the Kaj server whose pid file is in RUNTIME; varv-popup starts it, so no
  process of this test is its parent. Its environment tells it from a process
  that took over an old pid; its name does not, since VARV_POPUP_KAJ may be a
  build under any name."
  [runtime]
  (let [pid-file (fs/path runtime "kaj" "kaj.pid")
        pid (when (fs/exists? pid-file) (str/trim (slurp (str pid-file))))]
    (when (and pid (some #{(str "XDG_RUNTIME_DIR=" runtime)}
                         (try (str/split (slurp (str "/proc/" pid "/environ")) #"\u0000") (catch Exception _ nil))))
      (p/sh "kill" pid)
      (until "kaj to end" #(not (fs/exists? (str "/proc/" pid)))))))

(def ^:private evdev-codes
  "Linux's KEY_* codes. Kaj reads these and no keymap, so wtype, which makes up
  codes of its own, cannot type into it."
  (into {:escape 1 :return 28 :ctrl 29 \space 57}
        (mapcat (fn [[first-code row]] (map vector row (iterate inc first-code))))
        {16 "qwertyuiop" 30 "asdfghjkl" 44 "zxcvbnm"}))

(defn- key-events
  "The [ms type code value] events of typing KEYS: a string's characters one
  after the other, or a vector's keys as one chord."
  [keys]
  (let [change (fn [value k] [[0 1 (or (evdev-codes k) (throw (ex-info (str "no key code for " (pr-str k)) {}))) value] [0 0 0 0]])
        chord (fn [ks] (concat (mapcat #(change 1 %) ks) (mapcat #(change 0 %) (reverse ks))))]
    (into [] (map-indexed (fn [i [_ & e]] (into [(* 5 (inc i))] e)))
          (if (string? keys) (mapcat #(chord [%]) keys) (chord keys)))))

(defn- with-segel
  "Call F with segel --headless running in a runtime dir of its own under ROOT,
  where Kaj's socket is too, so neither can reach the person's session:
  {:ctl :start! :type! :kaj! :windows :popup-id :focused :procs}. Then stop what
  it started. PATH and ENVS are what programs in it get."
  [{:keys [segel kaj root envs]} f]
  (let [sock (str (fs/path root "segel.sock"))
        runtime (str (fs/create-dirs (fs/path root "run")))
        _ (fs/set-posix-file-permissions runtime "rwx------")
        ctl (fn [expr]
              (let [r (p/shell {:out :string :err :string :continue true :extra-env {"SEGEL_SOCKET" sock}} segel "ctl" expr)]
                (when (zero? (:exit r)) (try (edn/read-string (:out r)) (catch Exception _ nil)))))
        in-display (fn [extra cmd]
                     (into ["test-display" "--name" display "exec" "--" "env" "-u" "WAYLAND_DISPLAY"] cat [envs extra cmd]))
        segel-env [(str "XDG_RUNTIME_DIR=" runtime) (str "SEGEL_LISTEN_SOCKET=" sock) (str "SEGEL_SOCKET=" sock)
                   "SEGEL_NO_AUTOSTART=1" (str "RODER_SOCKET=" (fs/path root "roder.sock"))]
        log (str (fs/path root "segel.log"))
        v (p/process (in-display segel-env [segel "--headless"]) {:out log :err log})
        procs (atom [v])]
    (try
      (until "segel's Wayland socket" #(string? (ctl "(System/getenv \"WAYLAND_DISPLAY\")")) :ms 20000)
      (let [client-env (conj segel-env (str "WAYLAND_DISPLAY=" (ctl "(System/getenv \"WAYLAND_DISPLAY\")")))
            start! (fn [& cmd]
                     (let [log (str (fs/path root "clients.log"))
                           pr (p/process (in-display client-env cmd) {:out :append :out-file (fs/file log) :err :append :err-file (fs/file log)})]
                       (swap! procs conj pr)
                       pr))
            run (fn [& cmd] (apply p/shell {:out :string :err :string :continue true} (in-display client-env cmd)))
            windows #(ctl "(mapv #(select-keys % [:id :class :title]) (segel.main/windows))")]
        (f {:ctl ctl :start! start! :windows windows :procs procs
            :type! #(ctl (pr-str (list 'segel.core/inject-evdev! :keyboard (key-events %))))
            :kaj! (fn [& args] (json/parse-string (:out (apply run kaj args)) true))
            :stop-kaj! #(stop-kaj! runtime)
            :focused #(ctl "(:focused @segel.main/wm)")
            :box-of (fn [class] (some (fn [c] (when (= class (:class c)) (update-vals (select-keys c [:at :size]) (partial mapv long))))
                                      (json/parse-string (:out (run segel "ctl" "[:hyprctl \"clients\"]")) true)))
            :popup-id #(some (fn [w] (when (= class (:class w)) (:id w))) (windows))}))
      (finally
        (stop-kaj! runtime)
        (doseq [pr (reverse @procs)] (p/destroy-tree pr))))))

(defn- segel-focus!
  "Three Kaj tabs with the first active and focused, then the popup: what is
  focused and the tab group after C-n must equal what they were before it opened."
  [{:keys [ctl kaj! said open! type-into! type! closed!]}]
  (let [seen #(ctl "(let [st @segel.main/wm] {:focused (:focused st) :tree (get-in st [:ws-trees (:active-ws st)])})")
        ids #(ctl (pr-str (list 'mapv (list 'fn '[t] '(some (fn [w] (when (= t (:tag w)) (:id w))) (segel.main/windows)))
                                (mapv :tag (:tabs (kaj! "status"))))))]
    (dotimes [_ 3] (kaj! "ctl" "tab.new" "--" "sleep" "600"))
    (until "three Kaj tabs in segel" #(let [w (ids)] (and (= 3 (count w)) (every? some? w))))
    (kaj! "ctl" "tab.select" "1")
    (until "the first tab focused" #(= (first (ids)) (:focused (seen))))
    (kaj! "ctl" "wait" "5000" "settled")
    (let [before (seen)
          w (open!)]
      (type-into! "sent from over the first tab")
      (type! [:ctrl \n])
      (until "[popup] sent from over the first tab in the Router's outbox" #(said "sent from over the first tab"))
      (closed! w)
      (kaj! "ctl" "wait" "5000" "settled")
      (let [after (seen)]
        (println (format "  before %s, after %s" (pr-str before) (pr-str after)))
        (when-not (= before after)
          (throw (ex-info (str "focus or tab moved: before " (pr-str before) ", after " (pr-str after)) {})))))))

(defn- png-size
  "[width height] of the PNG at PATH, from its header, or nil when it is not one."
  [path]
  (let [b (fs/read-all-bytes path)
        u32 (fn [at] (reduce (fn [n i] (+ (* n 256) (bit-and 0xff (aget b (+ at i))))) 0 (range 4)))]
    (when (and (< 24 (alength b)) (= [0x89 0x50 0x4e 0x47] (map #(bit-and 0xff %) (take 4 b))))
      [(u32 16) (u32 20)])))

(defn- stripes-in?
  "Whether the PPM at PATH shows the red and blue of the window dragged over:
  a twentieth of its pixels or more lean each way. Text and background are grey."
  [path]
  (let [b (fs/read-all-bytes path)
        px #(bit-and 0xff (aget b %))
        ;; The pixels are the file's tail, whatever the header's length.
        lean (for [i (range (- (alength b) 3) 64 -51)] (- (px i) (px (+ i 2))))
        n (count lean)]
    (and (< 100 n)
         (every? #(< (/ n 20) (count (filter % lean))) [#(< 40 %) #(> -40 %)]))))

(defn- drag!
  "A left-button drag in headless segel from X,Y by DX,DY (layout px)."
  [ctl x y dx dy]
  (ctl (format "(segel.core/inject-pointer! %.1f %.1f)" (double x) (double y)))
  (Thread/sleep 100)
  (ctl "(segel.core/inject-button! 272 true)")
  (doseq [i (range 1 11)]
    (ctl (format "(segel.core/inject-pointer! %.1f %.1f)" (+ x (* i (/ dx 10.0))) (+ y (* i (/ dy 10.0)))))
    (Thread/sleep 40))
  (ctl "(segel.core/inject-button! 272 false)"))

(defn- segel-shot!
  "Cmd+Shift+I's path: varv-popup --shot pick puts slurp
  over the screen, a drag picks a region, grim takes it over segel's
  screencopy, the popup shows it above the box, and C-n sends the words with
  the picture: the Router's message names a private PNG of the region's size
  that varv's Claude engine attaches as an image. Then --shot screen and ESC:
  nothing is sent and the shot is deleted."
  [{:keys [root said read-probe state ctl start! kaj! type! type-into! windows popup-id box-of box-ready! closed!]}]
  (let [shots (fs/path root ".local" "state" "varv" "screenshots")
        popup! (fn [mode]
                 (fs/delete-if-exists (fs/path root "probe.edn"))
                 (start! "snabb" launcher "--shot" mode))
        shot-ready! (fn []
                      (box-ready!)
                      (until "the shot above the box (an old Tern shows none; set VARV_TERN)"
                             #(some #{"*varv popup shot*"} (:buffers (read-probe)))))
        evidence (System/getenv "VARV_POPUP_E2E_EVIDENCE")]
    ;; Something to take a picture of.
    (kaj! "ctl" "window.new" "--class" "dev.engstrand.PopupE2eTerm" "--title" "popup-e2e-shot" "--"
          "sh" "-c" "for i in 1 2 3 4 5 6; do printf '\\033[41m%30s\\033[44m%30s\\033[0m\\n' ' ' ' '; done; echo picture me; sleep 600")
    (until "a window to take" #(some (fn [w] (= "dev.engstrand.PopupE2eTerm" (:class w))) (windows)) :ms 20000)
    (Thread/sleep 1000)
    (let [pop (popup! "pick")
          [_ _ scale] (ctl "(segel.core/output-size)")
          ;; A drag of W x H layout px is a picture of about (W+1) x (H+1) times the scale.
          [w h] [200 110]
          [wx wy] (:at (box-of "dev.engstrand.PopupE2eTerm"))
          [ew eh] (map #(Math/round (* (double scale) (inc %))) [w h])]
      ;; slurp's layer surface is up once it is running; give it a frame.
      (until "slurp running" #(zero? (:exit (p/shell {:out :string :err :string :continue true} "pgrep" "-x" "slurp"))) :ms 10000)
      (Thread/sleep 700)
      ;; Across where the stripes turn from red to blue, 30 columns in.
      (drag! ctl (+ wx 125) (+ wy 4) w h)
      (until "the popup in segel (no popup: a segel without layer-shell surfaces leaves slurp waiting; build segel and set VARV_SEGEL)" popup-id :ms 20000)
      (shot-ready!)
      (until "the picture itself in the popup's window"
             #(let [ppm (str (fs/path root "popup.ppm"))
                    {[x y] :at [w h] :size} (box-of class)]
                (and (zero? (:exit (deref (start! "grim" "-t" "ppm" "-g" (format "%d,%d %dx%d" x y w h) ppm) 10000 {:exit 1})))
                     (stripes-in? ppm))))
      (when evidence
        (deref (start! "grim" (str (fs/path evidence "popup-with-shot.png"))) 10000 nil))
      (type-into! "what is in this picture")
      (type! [:ctrl \n])
      (until "[popup] with a picture in the Router's outbox" #(said "what is in this picture") :ms 10000)
      (closed! {:proc pop})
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
      (shot-ready!)
      (let [shot (first (remove before (map str (fs/glob shots "*.png"))))]
        (when-not shot (throw (ex-info "--shot screen took no picture" {})))
        (type! [:escape])
        (until "Normal state" #(= :normal (:mode (read-probe))))
        (type! [:escape])
        (closed! {:proc pop})
        (when (fs/exists? shot) (throw (ex-info "ESC kept the screenshot" {:shot shot})))
        (when (not= sent (count (:outbox @state))) (throw (ex-info "ESC sent something" {})))))))

(defn- script! [path & lines]
  (spit (str path) (str "#!/bin/sh\n" (str/join "\n" lines) "\n"))
  (fs/set-posix-file-permissions path "rwxr-xr-x")
  (str path))

(defn- exit-of
  "The exit code of PROC, a varv-popup, once it ends within MS."
  [proc ms]
  (:exit (or (deref proc ms nil) (throw (ex-info (str "varv-popup still runs after " ms " ms") {})))))

(defn- exit-codes!
  "What varv-popup makes of a Tern that ends badly and of a Kaj that quits."
  [{:keys [root start! kaj! stop-kaj! popup-id]}]
  (let [starts (fs/path root "starts")
        dies (script! (fs/path root "dies") (str "echo x >> '" starts "'") "exit 7")
        waits (script! (fs/path root "waits") "exec sleep 600")
        with-tern (fn [tern & args] (apply start! "env" (str "VARV_POPUP_TERN=" tern) "snabb" launcher args))
        code (exit-of (with-tern dies) 20000)]
    (when-not (= 7 code) (throw (ex-info (str "Tern exited 7 and varv-popup " code) {})))
    (fs/delete starts)
    (exit-of (with-tern dies "--warm") 20000)
    (let [n (count (fs/read-all-lines starts))]
      (when-not (= 2 n) (throw (ex-info (str "--warm started a Tern that dies at once " n " times, not 2") {}))))
    ;; Else the last popup, still closing, passes for the one started next.
    (until "the crashed popups to close" #(not (popup-id)))
    (let [warm (with-tern waits "--warm")]
      (until "the warm popup" popup-id :ms 20000)
      (stop-kaj!)
      (exit-of warm 40000)
      (when (:ok (kaj! "status")) (throw (ex-info "--warm started Kaj again after it was told to quit" {}))))))

(defn- run! [root {:keys [segel kaj]}]
  (let [results (atom [])
        {:keys [state stop]} (controller! root)
        probe (str (fs/path root "probe.edn"))
        notify-log (str (fs/path root "notify.log"))
        bin (str (fs/create-dirs (fs/path root "bin")))
        draft (fs/path root ".local" "state" "varv" "popup-draft.md")
        init (fs/path root ".config" "tern" "init.clj")
        env (merge (hermetic/dirs root)
                   (select-keys (System/getenv) ["VARV_SQLITE_LIB"])
                   {"VARV_POPUP_TERN" (System/getenv "VARV_TERN") "VARV_POPUP_KAJ" kaj "TERN_PROBE" probe "NOTIFY_LOG" notify-log
                    "TERN_VARV_SRC" (str (fs/path varv-dir "src")) "SHELL" "/bin/sh"
                    "PATH" (str bin ":" (System/getenv "PATH"))})
        ;; Unset over the display's own environment, which names the person's Kaj and segel.
        unset (into #{"KAJ_SOCKET" "KAJ_PROFILE" "SGTG2_SOCKET"} (remove (set (keys (hermetic/env)))) (keys (System/getenv)))
        envs (concat (mapcat #(vector "-u" %) (sort unset))
                     (for [[k v] (sort env) :when v] (str k "=" v)))
        read-probe #(when (fs/exists? probe) (try (edn/read-string (slurp probe)) (catch Exception _ nil)))
        ;; The words, before any picture's line.
        said (fn [text] (some #(= (str "[popup] " text) (first (str/split (str (:text %)) #"\n\n"))) (vals (:outbox @state))))
        box-ready! #(until "Tern's popup box in Insert state"
                           (fn [] (let [r (read-probe)] (and (= "*varv popup*" (:current r)) (= :insert (:mode r)))))
                           :ms 20000)
        type-into! (fn [{:keys [type!]} text]
                     (type! text)
                     (until (str "the box to hold " (pr-str text)) #(= text (:text (read-probe))) :ms 5000))
        open! (fn [{:keys [start! popup-id focused]}]
                (fs/delete-if-exists probe)
                (let [t0 (System/currentTimeMillis)
                      proc (start! "snabb" launcher)]
                  (until "the popup's window, focused" #(when-let [id (popup-id)] (= id (focused))) :ms 20000)
                  (let [shown (- (System/currentTimeMillis) t0)]
                    (box-ready!)
                    (println (format "  window shown after %d ms, box ready after %d ms" shown (- (System/currentTimeMillis) t0)))
                    {:proc proc})))
        closed! (fn [{:keys [popup-id]} {:keys [proc]}]
                  (until "the popup to close" #(not (popup-id)) :ms 10000)
                  (let [code (exit-of proc 5000)]
                    (when-not (= 0 code) (throw (ex-info (str "varv-popup exited " code) {})))))]
    (fs/create-dirs (fs/parent init))
    (spit (str init) probe-init)
    (spit (str (fs/path bin "notify-send")) fake-notify)
    (fs/set-posix-file-permissions (fs/path bin "notify-send") "rwxr-xr-x")
    (td "--size" "1400x900" "start")
    (try
      (with-segel {:segel segel :kaj kaj :root root :envs envs}
        (fn [{:keys [type! kaj!] :as ctx}]
          (let [type-into! (partial type-into! ctx)
                open! (partial open! ctx)
                closed! (partial closed! ctx)
                ctx (assoc ctx :root root :state state :said said :read-probe read-probe :box-ready! box-ready!
                           :type-into! type-into! :open! open! :closed! closed!)]
            (step results "Cmd+I's popup, with no Kaj running, opens focused on the box and no tab beside it; C-n sends it to the Router as [popup] and closes it"
                  #(let [w (open!)
                         {:keys [tabs windows]} (kaj! "status")]
                     (when-not (and (= [] tabs) (= ["native_sgtg2"] (map :mode windows)))
                       (throw (ex-info (str "Kaj has tabs " (pr-str tabs) " and windows " (pr-str windows)) {})))
                     (type-into! "hello from the popup larch")
                     (type! [:ctrl \n])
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
                     (type! [:escape])
                     (until "Normal state" (fn [] (= :normal (:mode (read-probe)))))
                     (type! [:escape])
                     (closed! w)
                     (when (said "a draft kept for later") (throw (ex-info "ESC sent the draft" {})))
                     (until "the draft on disk" (fn [] (and (fs/exists? draft) (= "a draft kept for later" (str/trim (slurp (str draft)))))) :ms 3000)))
            (step results "the next popup opens with the draft, and RET in Normal state sends it and removes the draft"
                  #(let [w (open!)]
                     (until "the draft in the box" (fn [] (= "a draft kept for later" (str/trim (str (:text (read-probe)))))))
                     (type! [:escape])
                     (until "Normal state" (fn [] (= :normal (:mode (read-probe)))))
                     (type! [:return])
                     (until "[popup] a draft kept for later in the Router's outbox" (fn [] (said "a draft kept for later")))
                     (closed! w)
                     (when (fs/exists? draft) (throw (ex-info "the sent draft stayed on disk" {})))))
            (step results "C-n leaves focus and the active Kaj tab on the window focused before the popup" #(segel-focus! ctx))
            (step results "Cmd+Shift+I: a dragged region goes with the words to the Router as a private PNG its Claude engine attaches; ESC deletes the shot and sends nothing"
                  #(segel-shot! ctx))
            (step results "varv-popup exits with Tern's code; --warm gives up on a Tern that dies at once twice, and does not bring back a Kaj that quit"
                  #(exit-codes! ctx)))))
      (finally (td "stop") (stop)))
    @results))

(defn- inside! [args]
  (let [root (System/getenv inside-var)
        results (run! root {:segel (segel-bin) :kaj (kaj-bin)})
        failed (remove :ok results)]
    (println (count results) "steps," (count failed) "failed; root" root)
    (spit (str (fs/path root "results.edn")) (pr-str results))
    (when (and (empty? failed) (not (some #{"--keep"} args))) (fs/delete-tree root))
    (System/exit (if (empty? failed) 0 1))))

(defn- outside! [args]
  (let [tern ((requiring-resolve 'varv.tern-e2e/tern-bin))]
    (when-not tern
      (binding [*out* *err*]
        (println "varv popup e2e: no Tern to test. Set VARV_TERN, put tern on PATH, or build it (bazel build //projects/tern)."))
      (System/exit 2))
    (when-not (and (segel-bin) (kaj-bin))
      (binding [*out* *err*] (println "varv popup e2e: needs segel (VARV_SEGEL) and kaj (VARV_POPUP_KAJ)."))
      (System/exit 2))
    (let [root (str (fs/create-temp-dir {:prefix "varv-popup-e2e"}))]
      (apply p/exec {:env (merge (hermetic/env) (hermetic/dirs root) {inside-var root "VARV_TERN" tern}
                                (select-keys (System/getenv) ["VARV_SEGEL" "VARV_POPUP_KAJ" "VARV_POPUP_E2E_EVIDENCE"])
                                (let [sqlite (fs/path (System/getProperty "user.home") ".guix-home/profile/lib/libsqlite3.so.0")]
                                  (when (fs/exists? sqlite) {"VARV_SQLITE_LIB" (str sqlite)})))
                     :dir varv-dir}
             "snabb" "--config" (str (fs/path varv-dir "bb.edn")) (str "-Duser.home=" root)
             "-m" "varv.popup-e2e" args))))

(defn -main [& args]
  (if (System/getenv inside-var) (inside! args) (outside! args)))
