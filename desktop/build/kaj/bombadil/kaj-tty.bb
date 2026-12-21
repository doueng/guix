#!/usr/bin/env snabb
;; Bombadil terminal-mode harness driving a real headless `segel` + real `kaj server`
;; + real `skal` + real `tern` (`varv inbox`). Every action checks segel's internal
;; FrameAudit oracle (tab-leak, reversal, ui-desync, mismatch-frames, blank-pane) plus
;; kaj invariants (tab count/focus agreement, atomic ?2004 paste, fractional touchpad
;; scroll proportionality, and two-panel `varv inbox` non-stall).

(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

(defn arg [flag]
  (second (drop-while #(not= flag %) *command-line-args*)))

(def segel-bin (or (arg "--segel") (System/getenv "SEGEL_BIN") "segel"))
(def kaj-bin (or (arg "--kaj") (System/getenv "KAJ_BIN") "kaj"))
(def tern-bin (or (arg "--tern") (System/getenv "TERN_BIN")))
(def root (let [parent (str (fs/absolutize (or (arg "--root") (str (fs/create-temp-dir {:prefix "kaj-tty-"})))))]
            (fs/create-dirs parent)
            (str (fs/create-temp-dir {:dir parent :prefix "run-"}))))
(def rng (java.util.Random. (Long/parseLong (or (arg "--seed") (System/getenv "KAJ_TTY_SEED") "1"))))
(defn pick [xs] (when (seq xs) (nth (vec xs) (.nextInt rng (count xs)))))

(def logf (io/writer (str root "/tty.log") :append true))

(defn log! [& xs]
  (locking logf
    (.write logf (str (System/currentTimeMillis) " " (str/join " " xs) "\n"))
    (.flush logf)))

(defn own! [proc]
  (locking logf (spit (str root "/pids") (str (.pid ^Process (:proc proc)) "\n") :append true))
  proc)

(def runtime (str root "/run"))
(def home (str root "/home"))
(def state-dir (str root "/state"))
(def cfg-dir (str root "/config"))
(def segel-sock (str runtime "/segel.sock"))
(def kaj-sock (str runtime "/kaj/kaj.sock"))

(defn setup-dirs! []
  (doseq [d [runtime home state-dir cfg-dir (str runtime "/kaj")]] (fs/create-dirs d))
  (fs/set-posix-file-permissions runtime "rwx------"))

(def segel-env
  (-> (into {} (System/getenv))
      (dissoc "WAYLAND_DISPLAY" "DISPLAY" "SWAYSOCK" "SEGEL_SOCKET"
              "SGTG2_SOCKET" "KAJ_SOCKET" "KAJ_PANE" "KAJ_NATIVE_FD"
              "DBUS_SESSION_BUS_ADDRESS" "WAYLAND_SOCKET" "VIRKE_FACTS_RUNTIME_DIR")
      (assoc "XDG_RUNTIME_DIR" runtime
             ;; The session's data dir holds varv's controller socket and token:
             ;; varv inbox would otherwise list the person's live threads.
             "XDG_DATA_HOME" (str root "/data")
             "SEGEL_SAO_SOCKET" (str runtime "/sao.sock")
             "VIRKE_FACTS_DISABLE" "1"
             "HOME" home
             "XDG_CONFIG_HOME" cfg-dir
             "XDG_STATE_HOME" state-dir
             "RODER_SOCKET" (str runtime "/roder.sock")
             "SEGEL_LISTEN_SOCKET" segel-sock
             "SEGEL_SOCKET" segel-sock
             "SEGEL_NO_AUTOSTART" "1"
             "SEGEL_FRAME_AUDIT" "1"
             "SEGEL_LOG" "1")))

(def live-paths
  "Where the person's session lives: a harness process must not be pointed there."
  (remove nil? [(System/getenv "XDG_RUNTIME_DIR") (System/getenv "XDG_DATA_HOME")
                (str (System/getProperty "user.home") "/.local")]))

(defn assert-isolated!
  "Refuse to start unless every socket, runtime and data path ENV hands its
  children is inside ROOT (wayland-N, sao.sock, factd, varv's controller)."
  [env root]
  (doseq [k ["XDG_RUNTIME_DIR" "XDG_DATA_HOME" "XDG_STATE_HOME" "XDG_CONFIG_HOME" "HOME" "SEGEL_SOCKET"
             "SEGEL_LISTEN_SOCKET" "SEGEL_SAO_SOCKET" "KAJ_SOCKET" "SGTG2_SOCKET" "RODER_SOCKET" "VIRKE_FACTS_RUNTIME_DIR"]
          :let [v (get env k)]
          :when (and v (not= "" v))]
    (when (or (not (str/starts-with? v root)) (some #(str/starts-with? v %) (remove #(str/starts-with? root %) live-paths)))
      (throw (ex-info (str "refusing: " k "=" v " is outside " root) {}))))
  (when (str/starts-with? (str (get env "WAYLAND_DISPLAY")) "/")
    (when-not (str/starts-with? (get env "WAYLAND_DISPLAY") root)
      (throw (ex-info (str "refusing: WAYLAND_DISPLAY outside " root) {})))))

(def segel-proc (atom nil))
(def segel-exit (atom nil))
(def kaj-proc (atom nil))
(def kaj-exit (atom nil))
(def kaj-env* (atom nil))

(def reached (atom {:tabs 0 :switch 0 :tab1 0 :paste 0 :scroll 0 :inbox 0
                     :reload 0 :restart 0 :pair 0 :nav 0 :select 0 :hints 0}))
;; KAJ_TTY_MUTANT plants the fault a new property must catch: pty kills a
;; shell across a reload, focus hands a raised pair tab to the thread pane,
;; noreconnect stops kaj while segel comes back, select drops the copy key,
;; hints breaks the URL at cell 128.
(def mutant (System/getenv "KAJ_TTY_MUTANT"))
(def sticky-bad (atom []))
(def last-action (atom "boot"))
(def last-screen (atom nil))
(def paste-seq (atom 0))
(def inbox-pane-id (atom nil))

(defn record-bad! [kind detail]
  (let [entry [kind detail]]
    (log! "BAD" kind detail)
    (swap! sticky-bad (fn [xs] (if (some #(= kind (first %)) xs) xs (conj xs entry))))))

(defn segel-ctl [expr]
  (if-not (and @segel-proc (p/alive? @segel-proc))
    {:ctl-error :down}
    (let [proc (p/process [segel-bin "ctl" expr] {:env segel-env :out :string :err :string :in nil})
          r (deref proc 4000 nil)]
      (cond
        (nil? r) (do (p/destroy-tree proc) {:ctl-error :timeout})
        (not (zero? (:exit r))) {:ctl-error :exit :code (:exit r) :err (str/trim (:err r))}
        :else (try (edn/read-string (:out r))
                   (catch Exception e {:ctl-error :edn :raw (str/trim (:out r)) :msg (ex-message e)}))))))

(defn kaj-ctl [& args]
  (if-not (and @kaj-proc (p/alive? @kaj-proc))
    {:ok false :ctl-error :down}
    (let [proc (p/process (into [kaj-bin "ctl"] args) {:env @kaj-env* :out :string :err :string :in nil})
          r (deref proc 4000 nil)]
      (cond
        (nil? r) (do (p/destroy-tree proc) {:ok false :ctl-error :timeout})
        (not (zero? (:exit r))) {:ok false :ctl-error :exit :code (:exit r) :err (str/trim (:err r))}
        (= "read" (first args)) {:ok true :text (:out r)}
        :else (try (json/parse-string (str/trim (:out r)) true)
                   (catch Exception e {:ok false :ctl-error :json :raw (str/trim (:out r)) :msg (ex-message e)}))))))

(defn b64 [^String s]
  (.encodeToString (java.util.Base64/getEncoder) (.getBytes s "UTF-8")))

(defn start-segel! []
  (assert-isolated! segel-env root)
  (let [proc (own! (p/process [segel-bin "--headless"]
                              {:env segel-env :dir root :in nil
                               :out (str root "/segel.out") :err (str root "/segel.err")}))]
    (reset! segel-proc proc)
    (future (let [r @proc] (reset! segel-exit (:exit r)) (log! "segel exited" (:exit r))))
    (loop [i 0]
      (when (and (< i 120) (not (fs/exists? segel-sock)) (p/alive? proc))
        (Thread/sleep 50)
        (recur (inc i))))
    ;; Enable glass + tab spring animation + compositor-internal FrameAudit oracle
    (segel-ctl "(do (segel.core/set-visuals! {:blur true :radius 11.0 :glass true :glass-layers true :resize-ms 100 :tab-ms 200}) (segel.main/set-rule! {:name \"glass-all\" :glass true}) (segel.core/set-frame-audit! true) (segel.core/reset-frame-audit!) :ok)")
    (let [wl (segel-ctl "(segel.core/socket-name)")]
      (when-not (string? wl)
        (throw (ex-info (str "headless segel failed to report socket-name: " (pr-str wl)) {})))
      (let [sgtg2 (str runtime "/segel-sgtg2-" wl ".sock")
            extra-bins (remove nil? [(when (str/includes? kaj-bin "/") (str (fs/parent (fs/absolutize kaj-bin))))
                                     (when (and tern-bin (str/includes? tern-bin "/")) (str (fs/parent (fs/absolutize tern-bin))))])
            path-env (if (seq extra-bins)
                       (str (str/join ":" extra-bins) ":" (get segel-env "PATH" ""))
                       (get segel-env "PATH" ""))]
        (reset! kaj-env* (assoc segel-env
                                "PATH" path-env
                                "WAYLAND_DISPLAY" wl
                                "SGTG2_SOCKET" sgtg2
                                "KAJ_SOCKET" kaj-sock
                                "KAJ_FOCUS" "1"
                                "KAJ_SHELL" "skal"))))))

(defn start-kaj! []
  (assert-isolated! @kaj-env* root)
  (let [proc (own! (p/process [kaj-bin "server"]
                              {:env @kaj-env* :dir root :in nil
                               :out (str root "/kaj.out") :err (str root "/kaj.err")}))]
    (reset! kaj-proc proc)
    (future (let [r @proc] (reset! kaj-exit (:exit r)) (log! "kaj exited" (:exit r))))
    (loop [i 0]
      (when (and (< i 120) (not (fs/exists? kaj-sock)) (p/alive? proc))
        (Thread/sleep 50)
        (recur (inc i))))
    ;; Wait for first pane to map in segel and shell prompt to appear
    (loop [i 0]
      (when (< i 60)
        (let [st (kaj-ctl "status")]
          (when (or (not (:ok st)) (empty? (:tabs st)))
            (Thread/sleep 50)
            (recur (inc i))))))
    (Thread/sleep 350)
    ;; Place cursor inside the main Kaj viewport once; subsequent scrolls after keyboard
    ;; tab switches rely on segel refreshing pointer focus on axis events.
    (segel-ctl "(do (segel.core/inject-pointer! 400 300) (segel.core/reset-frame-audit!) :ok)")))

(defn live-tabs []
  (let [st (kaj-ctl "status")]
    (when (:ok st) st)))

(defn active-tab [st]
  (let [tabs (:tabs st)
        seg-tag (segel-ctl "(let [st @segel.main/wm] (get-in st [:windows (:focused st) :tag]))")]
    (or (when (string? seg-tag)
          (some #(when (= seg-tag (:tag %)) %) tabs))
        (let [idx (or (:active st) 0)]
          (when (and (seq tabs) (< idx (count tabs)))
            (nth tabs idx))))))

(defn wait-read [pane-id pred timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [{:keys [ok text]} (kaj-ctl "read" (str pane-id))]
        (cond
          (and ok (pred (str text))) {:ok true :text (str text)}
          (< (System/currentTimeMillis) deadline) (do (Thread/sleep 50) (recur))
          :else {:ok false :text (str text)})))))

(defn pane-of [st pid]
  (some #(when (= pid (:id %)) %) (:tabs st)))

(defn wait-launched [pane-id pred timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [p (pane-of (live-tabs) pane-id)
            {:keys [ok text]} (kaj-ctl "read" (str pane-id))]
        (cond
          (or (= "native_sgtg2" (:mode p)) (pos? (or (:pair_id p) 0))
              (and ok (pred (str text)))) {:ok true :text (str text)}
          (< (System/currentTimeMillis) deadline) (do (Thread/sleep 50) (recur))
          :else {:ok false :text (str (:mode p) " " text)})))))

(defn exit-inbox-if-open! []
  (when-let [pid @inbox-pane-id]
    ;; Send Escape separately so Tern parses <Esc> + ':' instead of Alt-:
    (kaj-ctl "input" (str pid) (b64 "\u001b"))
    (Thread/sleep 60)
    (kaj-ctl "input" (str pid) (b64 ":qa!\r"))
    ;; Wait for pair pane to close and shell prompt to return
    (loop [i 0]
      (let [p (pane-of (live-tabs) pid)]
        (when (and (< i 25) (pos? (or (:pair_id p) 0)))
          (Thread/sleep 80)
          (recur (inc i)))))
    (Thread/sleep 120)
    (reset! inbox-pane-id nil)))

(defn shell-pids
  "The kaj daemon's children: one shell per pane (and pair pane)."
  []
  (when-let [pid (some-> @kaj-proc :proc (.pid))]
    (->> (fs/glob (str "/proc/" pid "/task") "*/children")
         (mapcat #(str/split (str/trim (slurp (str %))) #"\s+"))
         (remove str/blank?)
         set)))

(defn pane-ids [st]
  (set (concat (map :id (:tabs st)) (keep #(let [p (:pair_id %)] (when (pos? (or p 0)) p)) (:tabs st)))))

(defn answers?
  "Pane PID's shell still runs and reads its PTY: an echoed token comes back."
  [pid tag]
  (let [tok (str tag "_" (System/nanoTime))]
    (kaj-ctl "input" (str pid) (b64 (str "echo " tok "\r")))
    ;; A line that is only the token is the output, not the echoed command. Just
    ;; after a reload, under load, the shell answered after 4 s; past 8 s the
    ;; pane counts as holding its output.
    (or (:ok (wait-read pid (fn [s] (some #(= tok (str/trim %)) (str/split-lines s))) 8000))
        ;; Mute pane: record whether the text came late and whether a same-size
        ;; pane.resize (which re-syncs kaj's grid) makes new output visible.
        (let [late (:ok (wait-read pid (fn [s] (str/includes? s tok)) 30000))
              c (kaj-ctl "cursor" (str pid))
              _ (kaj-ctl "pane.resize" (str pid) (str (:cols c)) (str (:rows c)))
              tok2 (str "rz_" (System/nanoTime))
              _ (kaj-ctl "input" (str pid) (b64 (str "echo " tok2 "\r")))
              revived (:ok (wait-read pid #(str/includes? % tok2) 4000))]
          (spit (str root "/mute-diag.txt")
                (str "pane=" pid " tok=" tok " late=" late " cursor=" (pr-str c)
                     " visible-after-resize=" revived "\n")
                :append true)
          false))))

(defn tern-pane?
  "`varv inbox` runs Tern inside the varv process, so its pane is titled varv."
  [t]
  (contains? #{"tern" "varv"} (:title t)))

(defn ptys-kept!
  "After a reload or reconnect every pane BEFORE knew is there with the same
  shell process, and each idle shell still answers."
  [what before-st before-pids]
  (let [st (live-tabs)
        lost-panes (remove (pane-ids st) (pane-ids before-st))
        lost-pids (remove (or (shell-pids) #{}) before-pids)
        mute (doall (for [t (:tabs st) :when (and (not= (:id t) @inbox-pane-id) (not (tern-pane? t))
                                                 (not (answers? (:id t) what)))]
                      (:id t)))]
    (when (or (seq lost-panes) (seq lost-pids))
      (record-bad! "pty-lost" (str what " panes=" (vec lost-panes) " shells=" (vec lost-pids))))
    ;; A pane that kept its shell but showed no echo within 8 s: the PTY is
    ;; there and kaj holds the output (seen after kaj reload).
    (when (seq mute)
      (record-bad! "pane-output-held" (str what " mute=" (vec mute)
                                       (apply str (for [m mute :let [p (pane-of st m)]]
                                                    (str " pane " m " " (pr-str (select-keys p [:title :mode :status]))
                                                         " screen=" (pr-str (let [s (str/trim (str (:text (kaj-ctl "read" (str m)))))] (subs s (max 0 (- (count s) 200)))))))))))
    (empty? (concat lost-panes lost-pids mute))))

(def reload-n (atom 0))

(defn act-reload!
  "kaj reload onto a copy of its build at another path, so the daemon really
  execs (reloading onto the running build is a no-op)."
  []
  (let [st (live-tabs)
        pids (shell-pids)
        dir (str root "/kaj-build-" (swap! reload-n inc) "/bin")
        target (str dir "/kaj")]
    (if-not (:ok st)
      "reload no-status"
      (do (fs/create-dirs dir)
          (fs/copy (str (fs/canonicalize (or (fs/which kaj-bin) kaj-bin))) target {:replace-existing true})
          (let [r (p/sh {:env @kaj-env* :continue true} target "reload")
                after (loop [i 0]
                        (let [s (live-tabs)]
                          (if (or (= target (:exe s)) (>= i 60)) s (do (Thread/sleep 50) (recur (inc i))))))]
            (when (= mutant "pty")
              (some->> pids first (p/sh "kill" "-9")))
            (cond
              (not= target (:exe after))
              (do (record-bad! "reload-failed" (str "exit=" (:exit r) " " (str/trim (str (:out r) (:err r))) " exe=" (:exe after)))
                  "reload failed")
              (ptys-kept! "reload" st pids)
              (do (swap! reached update :reload inc) (str "reload ok reloads=" (:reloads after)))
              :else "reload lost ptys"))))))

(defn kaj-windows []
  (let [w (segel-ctl "(vec (vals (:windows @segel.main/wm)))")]
    (when (vector? w) (filter #(= "dev.engstrand.KajPane" (:class %)) w))))

(defn act-segel-restart!
  "Stop the headless segel and start another: it must take the display name
  back, and kaj must reconnect with a window per pane and every shell kept."
  []
  (let [st (live-tabs)
        pids (shell-pids)
        wl (get @kaj-env* "WAYLAND_DISPLAY")]
    (if-not (:ok st)
      "restart no-status"
      (do (some-> @segel-proc p/destroy-tree)
          (some-> @segel-proc (deref 5000 nil))
          ;; The dead segel's ctl socket file stays; start-segel! waits for the next one's.
          (fs/delete-if-exists segel-sock)
          (let [gone (:ok (kaj-ctl "wait" "10000" "wayland" "0"))]
            (start-segel!)
            (let [wl2 (get @kaj-env* "WAYLAND_DISPLAY")
                  kpid (some-> @kaj-proc :proc (.pid))
                  _ (when (= mutant "noreconnect") (p/sh "kill" "-STOP" (str kpid)))
                  back (:ok (kaj-ctl "wait" "10000" "wayland" "1"))
                  _ (when (= mutant "noreconnect") (p/sh "kill" "-CONT" (str kpid)))
                  want (count (pane-ids (live-tabs)))
                  wins (loop [i 0]
                         (let [n (count (kaj-windows))]
                           (if (or (= n want) (>= i 100)) n (do (Thread/sleep 100) (recur (inc i))))))]
              (segel-ctl "(do (segel.core/inject-pointer! 400 300) :ok)")
              (cond
                (not gone) (do (record-bad! "kaj-no-reconnect" "kaj never saw segel go") "restart unseen")
                (not= wl wl2) (do (record-bad! "kaj-no-reconnect" (str "segel came back on " wl2 ", not " wl)) "restart moved")
                (not back) (do (record-bad! "kaj-no-reconnect" (str "wayland stayed down on " wl2)) "restart no-reconnect")
                (not= wins want) (do (record-bad! "kaj-no-reconnect" (str "windows=" wins " panes=" want)) "restart windows")
                (ptys-kept! "restart" st pids)
                (do (swap! reached update :restart inc) (str "restart ok " wl2 " windows=" wins))
                :else "restart lost ptys")))))))

(defn focused-tag [] (segel-ctl "(let [st @segel.main/wm] (get-in st [:windows (:focused st) :tag]))"))

(defn segel-keys!
  "Type evdev key CODES through segel's keyboard, so they land where segel's focus is."
  [& codes]
  (doseq [c codes]
    (segel-ctl (str "(do (segel.core/inject-key! 0 " c " true) (segel.core/inject-key! 0 " c " false) :ok)"))
    (Thread/sleep 40)))

(defn wait-until [f ms]
  (loop [t 0] (or (f) (when (< t ms) (Thread/sleep 80) (recur (+ t 80))))))

(defn pair-check!
  "The raise-and-come-back half of act-pair-focus!: OWNER's tab at SLOT holds
  the pair PAIR with the list focused; W holds the files Tern edits."
  [owner slot pair w]
  (let [ptag (str "kaj-pane-" pair)
        other (if (< (count (:tabs (live-tabs))) 2) (do (kaj-ctl "tab.new") (wait-until #(>= (count (:tabs (live-tabs))) 2) 3000) "9") (str (if (= slot 1) 2 1)))]
    (kaj-ctl "tab.select" other)
    (wait-until #(not (#{(str "kaj-pane-" owner) ptag} (focused-tag))) 3000)
    (kaj-ctl "tab.select" (str slot))
    (wait-until #(#{(str "kaj-pane-" owner) ptag} (focused-tag)) 3000)
    ;; Observation window: the escaped bug snapped focus back to the owner a
    ;; frame or two after the raise, so judge only after 300 ms of quiet.
    (Thread/sleep 300)
    (when (= mutant "focus")
      (kaj-ctl "pair.focus" (str owner))
      (wait-until #(= (str "kaj-pane-" owner) (focused-tag)) 3000))
    (let [back (focused-tag)]
      (if (not= back ptag)
        (do (record-bad! "pair-focus-lost" (str "raised tab focused " back ", the list is " ptag)) "pair lost")
        (do (swap! reached update :pair inc)
            ;; j j i x Esc: down two lines in the list and mark the line. A stall in
            ;; segel between a key's press and release repeats it, so any line below
            ;; the first shows j moved in the list.
            (segel-keys! 36 36 23 45 1)
            ;; :wa goes straight to the PTY and can overtake keys still crossing
            ;; segel and Wayland under load, so let them land and resend it.
            (let [ok (wait-until #(do (Thread/sleep 400)
                                      (kaj-ctl "input" (str pair) (b64 ":wa\r"))
                                      (Thread/sleep 300)
                                      (some (fn [l] (str/starts-with? l "x")) (rest (str/split-lines (slurp (str w "/b.txt"))))))
                                 4000)
                  a (slurp (str w "/a.txt"))]
              (if (and ok (= a "thread 1\nthread 2\n"))
                (do (swap! reached update :nav inc) "pair ok nav ok")
                (do (record-bad! "pair-keys-elsewhere" (str "b.txt=" (pr-str (slurp (str w "/b.txt"))) " a.txt=" (pr-str a)))
                    "pair nav lost"))))))))

(defn act-pair-focus!
  "A Tern pair (thread over list, as the Inbox lays it out) with the list
  focused keeps the list focused across another tab's raise and back, and j/k
  typed through segel then move in the list."
  []
  (exit-inbox-if-open!)
  (let [st (live-tabs)
        t (active-tab st)
        w (str home "/pair-" (System/nanoTime))]
    (if (or (nil? t) (pos? (or (:pair_id t) 0)) (tern-pane? t))
      "pair skip"
      (let [owner (:id t)
            slot (inc (.indexOf ^java.util.List (mapv :id (:tabs st)) owner))
            quit! (fn [] (kaj-ctl "input" (str owner) (b64 "\u001b")) (Thread/sleep 60)
                    (kaj-ctl "input" (str owner) (b64 ":qa!\r"))
                    (wait-until #(zero? (or (:pair_id (pane-of (live-tabs) owner)) 0)) 3000))]
        (fs/create-dirs w)
        (spit (str w "/a.txt") "thread 1\nthread 2\n")
        (spit (str w "/b.txt") "list 1\nlist 2\nlist 3\nlist 4\n")
        (kaj-ctl "input" (str owner) (b64 (str "cd " w "; TERN_LEADER=/dev/null tern b.txt\r")))
        ;; Tern draws over SGTG v2 here, so kaj ctl read is blank: wait for its title.
        (if-not (wait-until #(tern-pane? (pane-of (live-tabs) owner)) 8000)
          (do (record-bad! "pair-focus-lost" "tern did not start") "pair no-tern")
          ;; Tern draws over SGTG v2, so kaj ctl shows no ready prompt to wait on;
          ;; give it time to read its tty before typing commands at it.
          (do (Thread/sleep 1500)
              (doseq [cmd [":split\r" ":e a.txt\r" ":pair 8\r"]] (kaj-ctl "input" (str owner) (b64 cmd)) (Thread/sleep 150))
              (let [pair (wait-until #(let [p (:pair_id (pane-of (live-tabs) owner))] (when (pos? (or p 0)) p)) 8000)
                    ptag (str "kaj-pane-" pair)
                    r (cond
                        (not pair) (do (record-bad! "pair-focus-lost" "the pair pane never opened") "pair no-pair")
                        (not (wait-until #(some (fn [x] (= ptag (:tag x))) (kaj-windows)) 4000)) "pair unmapped"
                        :else (do (kaj-ctl "pair.focus" (str pair))
                                  (wait-until #(= ptag (focused-tag)) 3000)
                                  (pair-check! owner slot pair w)))]
                (quit!)
                r)))))))

(defn act-select!
  "Drag across a row with segel's pointer, copy (Ctrl+Insert) and read
  the clipboard back from the test segel with wl-paste."
  []
  (let [st (live-tabs)
        t (active-tab st)]
    (if (or (nil? t) (= (:id t) @inbox-pane-id) (tern-pane? t) (pos? (or (:pair_id t) 0)))
      "select skip"
      (let [pid (:id t)
            line (str "sel-" (.nextInt rng 100000) " drag-" (apply str (repeat (inc (.nextInt rng 4)) "word ")) "end")
            env @kaj-env*
            paste #(:out (p/sh {:env env :continue true :err :discard} "timeout" "3" "wl-paste" "--no-newline"))]
        (kaj-ctl "input" (str pid) (b64 (str "clear; echo '" line "'\r")))
        (let [{:keys [ok text]} (wait-read pid #(some (fn [l] (= line (str/trimr l))) (str/split-lines %)) 3000)
              row (when ok (.indexOf ^java.util.List (mapv str/trimr (str/split-lines text)) line))
              win (segel-ctl (str "(some #(when (= " (pr-str (str "kaj-pane-" pid)) " (:tag (get-in @segel.main/wm [:windows (:id %)]))) (select-keys % [:x :y :w :h])) (segel.core/scene-windows))"))
              {:keys [cols rows]} (pane-of (live-tabs) pid)]
          (if-not (and ok (map? win) cols rows (>= row 0))
            (str "select no-geometry " (pr-str win))
            (let [cw (/ (double (:w win)) cols) ch (/ (double (:h win)) rows)
                  at (fn [c] (format "(segel.core/inject-pointer! %.1f %.1f)" (+ (:x win) (* (+ c 0.5) cw)) (+ (:y win) (* (+ row 0.5) ch))))]
              (p/sh {:env env :continue true :out :discard :err :discard} "timeout" "3" "wl-copy" "NOTHING")
              (segel-ctl (str "(do " (at 0) " :ok)"))
              (Thread/sleep 50)
              (segel-ctl "(do (segel.core/inject-button! 272 true) :ok)")
              (doseq [c (range 1 (+ 3 (count line)))] (segel-ctl (str "(do " (at c) " :ok)")))
              (segel-ctl "(do (segel.core/inject-button! 272 false) :ok)")
              (Thread/sleep 100)
              (when-not (= mutant "select")
                (segel-ctl "(do (segel.core/inject-key! 2 110 true) (segel.core/inject-key! 2 110 false) :ok)"))
              (let [got (wait-until #(= line (paste)) 2000)
                    now-clip (paste)]
                (segel-ctl "(do (segel.core/inject-pointer! 400 300) :ok)")
                (if got
                  (do (swap! reached update :select inc) (str "select ok " (pr-str line)))
                  (do (record-bad! "select-clipboard" (str "want " (pr-str line) " clipboard " (pr-str now-clip)))
                      "select wrong"))))))))))

(defn act-hints!
  "Cmd+Y's hints (kaj ctl hints) carry a URL longer than 128 cells and
  a thread id whole."
  []
  (let [st (live-tabs)
        t (active-tab st)]
    (if (or (nil? t) (= (:id t) @inbox-pane-id) (tern-pane? t))
      "hints skip"
      (let [pid (:id t)
            cols (or (:cols t) 140)
            n (+ 129 (.nextInt rng (max 1 (- (min cols 220) 132))))
            head "https://example.com/"
            url (str head (apply str (take (- n (count head) 4) (cycle "seg-ment/"))) "?q=1")
            tid (str "T" (+ 100 (.nextInt rng 9900)))]
        (kaj-ctl "input" (str pid) (b64 (str "clear; echo '"
                                              (if (= mutant "hints") (str (subs url 0 128) "'; echo '" (subs url 128)) url)
                                              "'; echo " tid "\r")))
        (if-not (:ok (wait-read pid #(some (fn [l] (= tid (str/trim l))) (str/split-lines %)) 3000))
          "hints no-echo"
          (let [texts (set (map :text (:hints (kaj-ctl "hints" (str pid)))))]
            (if (and (texts url) (texts tid))
              (do (swap! reached update :hints inc) (str "hints ok url=" (count url)))
              (do (record-bad! "hint-truncated" (str "url " (count url) " whole=" (boolean (texts url)) " id " tid "=" (boolean (texts tid))
                                                       " got=" (pr-str (filter #(str/starts-with? (str %) head) texts))))
                  "hints truncated"))))))))

(defn act-new-tab! []
  (let [st (live-tabs)]
    (if (and st (< (count (:tabs st)) 5))
      (let [r (kaj-ctl "tab.new")]
        (Thread/sleep 200)
        (let [st2 (live-tabs)]
          (when st2 (swap! reached update :tabs max (count (:tabs st2)))))
        (str "tab.new " (:pane_id r)))
      "tab.new skip-max")))

(defn act-close-tab! []
  (let [st (live-tabs)]
    (if (and st (> (count (:tabs st)) 1))
      (let [t (active-tab st)
            pid (:id t)]
        (when (= pid @inbox-pane-id) (reset! inbox-pane-id nil))
        (kaj-ctl "tab.close" (str pid) "--force")
        (Thread/sleep 150)
        (str "tab.close " pid))
      "tab.close skip-1")))

(defn act-switch-slot! [slot]
  (let [st (live-tabs)
        tabs (:tabs st)]
    (if (seq tabs)
      (let [cur-idx (or (:active st) 0)
            target-idx (min (dec slot) (dec (count tabs)))
            target-tag (:tag (nth tabs target-idx))
            ;; Focus via segel vm/focus! (exercises exact compositor tab-bar spring & focus path)
            res (segel-ctl (format "(let [w (first (filter #(= %s (:tag %%)) (vals (:windows @segel.main/wm))))] (when w (segel.main/focus! (:id w)) (:id w)))" (pr-str target-tag)))]
        (swap! reached update :switch inc)
        (when (and (= target-idx 0) (> cur-idx 0))
          (swap! reached update :tab1 inc))
        ;; Let the 200ms tab spring run to completion so FrameAudit inspects EVERY frame!
        (Thread/sleep 260)
        (str "focus slot=" slot " win=" res))
      "focus no-tabs")))

(defn act-next-prev! [dir]
  (let [st (live-tabs)]
    (if (and st (> (count (:tabs st)) 1))
      (let [cur-idx (or (:active st) 0)
            r (kaj-ctl (if (= dir :next) "tab.next" "tab.prev"))]
        (swap! reached update :switch inc)
        (when (and (= 0 (:active r)) (> cur-idx 0))
          (swap! reached update :tab1 inc))
        (Thread/sleep 260)
        (str (name dir) " -> " (:active r)))
      "next/prev skip-1")))

(defn act-paste! []
  (let [st (live-tabs)
        t (active-tab st)]
    (cond
      (nil? t) "paste no-tab"
      (= (:id t) @inbox-pane-id) "paste skip-inbox"
      :else
      (let [pid (:id t)
            tok (str "BPTOK_" (swap! paste-seq inc) "_ATOMIC")
            ;; Ensure prompt is ready and ?2004h active in skal
            _ (kaj-ctl "input" (str pid) (b64 "\u0015"))
            _ (Thread/sleep 60)
            pr (kaj-ctl "paste" (str pid) (b64 (str "echo " tok)))]
        (cond
          (not (:ok pr)) (do (record-bad! "paste-failed" (pr-str pr)) "paste fail")
          (not (:bracketed pr)) (do (record-bad! "paste-not-bracketed" (str "pane=" pid " " (pr-str pr))) "paste unbracketed")
          :else
          (do
            (kaj-ctl "input" (str pid) (b64 "\r"))
            (let [{:keys [ok text]} (wait-read pid #(str/includes? % tok) 2000)]
              (if ok
                (do (swap! reached update :paste inc) (str "paste ok " tok))
                (do (record-bad! "paste-corrupted" (str "missing " tok " got=" (subs text 0 (min 120 (count text)))))
                    "paste missing")))))))))

(defn act-scroll! []
  (let [st (live-tabs)
        t (active-tab st)]
    (cond
      (nil? t) "scroll no-tab"
      (= (:id t) @inbox-pane-id) "scroll skip-inbox"
      :else
      (let [pid (:id t)
            ;; Generate enough scrollback lines on the primary screen (like agy / skal)
            _ (kaj-ctl "input" (str pid) (b64 "seq 1 90\r"))
            _ (wait-read pid #(str/includes? % "\n90") 2000)
            st0 (live-tabs)
            p0 (pane-of st0 pid)
            sb0 (or (:sb_count p0) 0)]
        (if (<= sb0 0)
          (do (record-bad! "scrollback-empty" (str "pane=" pid " sb_count=" sb0))
              "scrollback empty")
          (let [offset #(or (:scroll_offset (pane-of (live-tabs) pid)) 0)
                ;; 1) 3 tiny sub-threshold touchpad ticks (-2.0 * 0.5 = -1.0 px each -> -3 px < 12 px)
                ;;    MUST NOT jump scrollback (not oversensitive).
                ;;    Do NOT call inject-pointer! here so we also prove segel updates pointer focus
                ;;    on axis events after keyboard tab switches!
                r1 (segel-ctl "(do (dotimes [_ 3] (segel.core/scroll! -2.0)) :ok)")
                _ (Thread/sleep 60)
                off-tiny (offset)
                ;; 2) Real two-finger scroll-up swipe: 8 ticks of -10.0 px, then the lift.
                ;; No sleep or poll below: segel flushes each tick to kaj before its ctl returns,
                ;; and kaj reads its Wayland socket before it answers a ctl.
                r2 (segel-ctl "(do (dotimes [_ 8] (segel.core/scroll! -10.0)) (segel.core/scroll! 0.0) :ok)")
                off-up (offset)
                ;; 3) Scroll back down to bottom. The lift above may leave the view coasting on for
                ;; a second or more, tens of lines when a loaded machine spreads the ticks over a
                ;; few ms, so no fixed swipe is long enough. The first tick down stops the coast;
                ;; the fingers then travel exactly the lines still above the bottom (12 px each).
                r3 (segel-ctl "(do (segel.core/scroll! 10.0) :ok)")
                held (offset)
                r4 (segel-ctl (str "(do (dotimes [_ " (+ 2 (quot (+ (* 12 held) 9) 10)) "] (segel.core/scroll! 10.0)) :ok)"))
                off-down (offset)
                r5 (segel-ctl "(do (segel.core/scroll! 0.0) :ok)")]
            (swap! reached update :scroll inc)
            (cond
              (not-every? #{:ok} [r1 r2 r3 r4 r5])
              (do (record-bad! "scroll-did-not-move" (str "segel-ctl error: " (pr-str [r1 r2 r3 r4 r5])))
                  "scroll ctl-err")
              (pos? off-tiny)
              (do (record-bad! "scroll-oversensitive" (str "3 tiny -2px ticks moved scroll_offset=" off-tiny))
                  "scroll oversensitive")
              (<= off-up 0)
              (do (record-bad! "scroll-did-not-move" (str "pane=" pid " sb=" sb0 " off_up=" off-up))
                  "scroll stuck")
              (> off-down 0)
              (do (record-bad! "scroll-did-not-return" (str "pane=" pid " off_up=" off-up " held=" held " off_down=" off-down))
                  "scroll no-return")
              :else (str "scroll ok sb=" sb0 " up=" off-up))))))))

(defn act-varv-inbox! []
  (let [st (live-tabs)
        t (active-tab st)]
    (if (nil? t)
      "inbox no-tab"
      (let [pid (:id t)]
        (if (= pid @inbox-pane-id)
          (do (exit-inbox-if-open!) "inbox closed")
          ;; Run real `varv inbox` -> Tern in PTY mode + kaj pair.open -> two separate
          ;; dev.engstrand.KajPane glass windows stacked vertically with a compositor gap!
          (let [_ (kaj-ctl "input" (str pid) (b64 "TERN_LEADER=/dev/null varv inbox\r"))
                ;; Wait for Tern alt-screen / split Inbox UI AND its bottom glass pair window
                ;; Tern in kaj takes the pane natively (mode native_sgtg2) and draws over
                ;; sgtg2, so the PTY text keeps the echoed command: launched = kaj reports
                ;; the native mode or the pair, or a PTY-mode Tern drew the Inbox.
                {:keys [ok text]} (wait-launched pid
                                                 #(and (not (str/includes? % "TERN_LEADER=/dev/null varv inbox"))
                                                       (or (str/includes? % "varv inbox")
                                                           (str/includes? % "Last message")
                                                           (str/includes? % "T5")
                                                           (str/includes? % "no controller")
                                                           (re-find #"(?m)^[ \t]*[•✓*]" %)))
                                                 5000)]
            (if-not ok
              (do (record-bad! "varv-inbox-stalled" (str "pane=" pid " screen=" (subs text 0 (min 160 (count text)))))
                  (kaj-ctl "input" (str pid) (b64 "\u0003"))
                  "inbox stalled")
              ;; Wait up to 3s for Tern's pair bottom window to attach and stack below in segel
              (let [pair-res
                    (loop [i 0]
                      (let [p (pane-of (live-tabs) pid)
                            pr-id (or (:pair_id p) 0)
                            placed (when (pos? pr-id)
                                     (segel-ctl (format "(let [st @segel.main/wm ws (:active-ws st) wins (:windows st) by-tag (into {} (keep (fn [[id w]] (when-let [tg (:tag w)] [tg id])) wins)) tid (by-tag \"kaj-pane-%d\") bid (by-tag \"kaj-pane-%d\") solved (:windows (segel.state/solve-ws st ws)) by-id (into {} (map (juxt :id identity) solved))] {:top (by-id tid) :bottom (by-id bid)})" pid pr-id)))
                            top (:top placed)
                            bot (:bottom placed)]
                        (cond
                          (and top bot (>= (:y bot) (+ (:y top) (:h top) 4)))
                          {:ok true :pair-id pr-id :top top :bottom bot}
                          (< i 30) (do (Thread/sleep 100) (recur (inc i)))
                          :else {:ok false :pair-id pr-id :placed placed})))]
                (reset! inbox-pane-id pid)
                ;; Verify alt-screen scroll doesn't crash Tern, then quit cleanly
                (segel-ctl "(do (dotimes [_ 5] (segel.core/scroll! 10.0)) (segel.core/scroll! 0.0) :ok)")
                (Thread/sleep 100)
                (exit-inbox-if-open!)
                (let [leftover (or (:pair_id (pane-of (live-tabs) pid)) 0)]
                  (cond
                    (not (:ok pair-res))
                    (do (record-bad! "varv-inbox-no-glass-pair" (pr-str pair-res))
                        "inbox no-pair")
                    (pos? leftover)
                    (do (record-bad! "varv-inbox-pair-leak" (str "pair_id=" leftover " lingered after :qa!"))
                        "inbox pair-leak")
                    :else
                    (do (swap! reached update :inbox inc)
                        (str "inbox glass-pair ok pair=" (:pair-id pair-res)
                             " gap=" (- (:y (:bottom pair-res)) (+ (:y (:top pair-res)) (:h (:top pair-res))))))))))))))))

(defn act! [k]
  (case k
    \n (act-new-tab!)
    \d (act-close-tab!)
    \1 (act-switch-slot! 1)
    \2 (act-switch-slot! 2)
    \3 (act-switch-slot! 3)
    \4 (act-switch-slot! 4)
    \l (act-next-prev! :next)
    \h (act-next-prev! :prev)
    \p (act-paste!)
    \s (act-scroll!)
    \i (act-varv-inbox!)
    \r (act-reload!)
    \R (act-segel-restart!)
    \f (act-pair-focus!)
    \m (act-select!)
    \y (act-hints!)
    \. (do (Thread/sleep 120) "tick")
    (str "noop " (int k))))

(defn collect-bad [st audit segel-wins]
  (let [bad (transient @sticky-bad)]
    (when (map? audit)
      (when (pos? (or (:tab-leak audit) 0))
        (conj! bad ["tab-blue-leak" (str "frames=" (:tab-leak audit))]))
      (when (pos? (or (:reversal audit) 0))
        (conj! bad ["tab-reversal" (str "frames=" (:reversal audit))]))
      (when (pos? (or (:ui-desync audit) 0))
        (conj! bad ["ui-desync" (str "frames=" (:ui-desync audit))]))
      (when (pos? (or (:mismatch-frames audit) 0))
        (conj! bad ["damage-mismatch" (str "frames=" (:mismatch-frames audit))]))
      (when (pos? (or (:blank-pane audit) 0))
        (conj! bad ["blank-pane" (str "frames=" (:blank-pane audit))])))
    (when (and (:ok st) (vector? segel-wins))
      (let [pair-n (count (filter #(pos? (or (:pair_id %) 0)) (:tabs st)))
            kaj-n (+ (count (:tabs st)) pair-n)
            seg-n (count (filter #(= "dev.engstrand.KajPane" (:class %)) segel-wins))]
        (when (not= kaj-n seg-n)
          (conj! bad ["tab-mismatch" (str "kaj=" kaj-n " segel=" seg-n)]))))
    (persistent! bad)))

(defn draw! []
  (locking logf
    (let [s-alive (and @segel-proc (p/alive? @segel-proc))
          k-alive (and @kaj-proc (p/alive? @kaj-proc))
          st (when k-alive (live-tabs))
          audit (when s-alive (segel-ctl "(segel.core/frame-audit)"))
          wins (when s-alive (segel-ctl "(vec (vals (:windows @segel.main/wm)))"))
          lines (transient [])]
      (cond
        (not s-alive) (conj! lines (str "SEGEL DOWN exit=" @segel-exit))
        (not k-alive) (conj! lines (str "KAJ DOWN exit=" @kaj-exit))
        (not (:ok st)) (conj! lines (str "KAJ HUNG " (pr-str st)))
        (not (map? audit)) (conj! lines (str "SEGEL HUNG " (pr-str audit)))
        :else
        (let [rc @reached
              bad (collect-bad st audit wins)]
          (conj! lines (format "KAJ UP tabs=%d active=%d audited=%d tab-leak=%d rev=%d mismatch=%d"
                               (count (:tabs st)) (or (:active st) 0)
                               (or (:frames-audited audit) 0)
                               (or (:tab-leak audit) 0)
                               (or (:reversal audit) 0)
                               (or (:mismatch-frames audit) 0)))
          (conj! lines (str "REACH " (str/join " " (for [[k n] (sort-by key rc)] (str (name k) "=" n)))))
          (doseq [b bad]
            (conj! lines (str "BAD " (str/join " " (map pr-str b)))))))
      (conj! lines (str "ACT " @last-action))
      (let [out (persistent! lines)]
        (when (not= out @last-screen)
          (reset! last-screen out)
          (when (some #(str/starts-with? % "BAD") out) (log! "screen" (pr-str out)))
          (print (str "\u001b[H\u001b[2J" (str/join "\r\n" out) "\r\n"))
          (flush))))))

(defn cleanup! []
  (when @kaj-proc (try (p/destroy-tree @kaj-proc) (catch Exception _ nil)))
  (when @segel-proc (try (p/destroy-tree @segel-proc) (catch Exception _ nil))))

(defn -main []
  (setup-dirs!)
  (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable cleanup!))
  (p/shell {:in :inherit :out :inherit :err :string :continue true} "stty" "raw" "-echo")
  (start-segel!)
  (start-kaj!)
  (draw!)
  (let [in System/in]
    (loop []
      (let [b (.read in)]
        (when (>= b 0)
          (let [k (char b)
                r (try (act! k) (catch Exception e (log! "act" k (ex-message e)) (str "error " (ex-message e))))]
            (log! "key" (pr-str k) "->" (pr-str r))
            (reset! last-action (str k " " (let [s (str r)] (subs s 0 (min 90 (count s))))))
            (reset! last-screen nil)
            (try (draw!) (catch Exception e (log! "draw" (ex-message e))))
            (recur)))))))

(-main)
