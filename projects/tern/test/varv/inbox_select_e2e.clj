(ns inbox-select-e2e
  "Selecting text in varv's Inbox with the pointer. Run inside `segel
  --headless-eval` (inbox_select_e2e.sh): a real headless segel, an isolated
  Kaj on it, and Tern's Inbox (a fake controller) in its two native panes, the
  thread over the list. In each pane, through segel's pointer and keys: a
  triple-click finds the row of a known line, a drag over part of it (forwards
  and backwards) copies exactly those columns, a double-click its word, and a
  click alone copies nothing. The line round the pane with the keys is on that
  pane's edge on all four sides, in a screenshot of each. V changes no pixel outside the
  selected line, and Escape puts those back. Prints INBOX-SELECT-E2E OK, or FAILED with what each gesture
  copied. KAJ_BIN and TERN_BIN pick the binaries."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [segel.core :as core]
            [segel.main :as vm]))

(defn pump-until! [pred ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (doseq [ev (core/step! 5)] (vm/handle-event! ev))
      (or (pred) (if (< (System/currentTimeMillis) deadline) (recur) false)))))
(defn pump! [ms] (pump-until! (constantly false) ms))

(def root (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def rt (str (fs/create-temp-dir {:prefix "inbox-select-"})))
(def home (str rt "/home"))
(def bin (str rt "/bin"))
(def cfg (str home "/.config/tern"))
(doseq [d [home bin cfg]] (fs/create-dirs d))
(def kaj-bin (str (fs/absolutize (or (System/getenv "KAJ_BIN") (fs/which "kaj")))))
(def tern-bin (str (fs/absolutize (or (System/getenv "TERN_BIN") (str root "/rel/tern")))))
;; Tern opens the list's pane with the kaj on its PATH.
(fs/create-sym-link (str bin "/kaj") kaj-bin)

;; The title of the one thread: in the list, and over the thread's page.
(def line "alpha bravo-charlie delta")
(spit (str cfg "/init.clj")
      (str/join "\n"
                ["(ns user.config (:require [tern.api :as t] [tern.mod.varv :as varv]))"
                 "(t/reload-on-save! false)"
                 (str "(load-file " (pr-str (str root "/src/clj/tern/mod/varv.clj")) ")")
                 "(t/modules! :varv)"
                 "(alter-var-root #'varv/listen! (constantly (fn [])))"
                 "(alter-var-root #'varv/fetch-progress (constantly (fn [_] [])))"
                 (str "(alter-var-root #'varv/fetch (constantly (fn [] "
                      (pr-str {:sections {:badge 1 :sections [{:section :you :threads [{:id "T1" :title line} {:id "T2" :title "second"}]}]}
                               :lines []}) ")))")
                 (str "(alter-var-root #'varv/call! (constantly (fn [{:keys [command]}] (case command :thread "
                      (pr-str {:id "T1" :title line :asks []}) " nil))))")]))

(def env {"WAYLAND_DISPLAY" (core/socket-name) "SEGEL_SOCKET" (core/ipc-path) "HOME" home
          "PATH" (str bin ":" (System/getenv "PATH"))
          "KAJ_SOCKET" (str (System/getenv "XDG_RUNTIME_DIR") "/kaj/kaj.sock")
          "KAJ_SHELL" "/bin/sh" "SHELL" "/bin/sh" "TERN_LEADER" "/dev/null" "TERN_VARV" "inbox"
          "TERN_VARV_SRC" (or (System/getenv "TERN_VARV_SRC") (str (fs/home) "/projects/varv/src"))
          "XDG_CONFIG_HOME" (str home "/.config") "XDG_STATE_HOME" (str home "/.state")})

(defn run-cmd [argv]
  (let [pr (p/process argv {:extra-env env :out :string :err :string})]
    (pump-until! #(not (.isAlive (:proc pr))) 5000)
    (when (.isAlive (:proc pr)) (p/destroy pr))
    (let [r @pr] (str (:out r) (:err r)))))
(defn ctl [& args] (str/trim (run-cmd (into [kaj-bin "ctl"] args))))
(defn tab [] (try (first (:tabs (json/parse-string (ctl "status") true))) (catch Exception _ nil)))
(defn say [& xs] (apply println "  " xs) (flush))

(defn slot
  "Where segel shows Kaj's pane ID: {:x :y :w :h}."
  [id]
  (let [tag (str "kaj-pane-" id)
        win (some (fn [[k w]] (when (= tag (:tag w)) k)) (:windows @vm/wm))]
    (some #(when (= win (or (:id %) (:win %))) %) (core/scene-windows))))

;; Kaj sizes a grid to its slot less 10 and 8 px of padding a side (vt_pane.zig
;; resizeFromPixels), and tells a native pane to draw it there.
(def pad [10 8])
(defn point!
  "The pointer to the middle of cell [COL ROW] of a pane in SLOT of COLS by ROWS cells."
  [{:keys [x y w h]} [cols rows] [col row]]
  (core/inject-pointer! (+ x (first pad) (* (+ col 0.5) (/ (- w 20.0) cols)))
                        (+ y (second pad) (* (+ row 0.5) (/ (- h 16.0) rows))))
  (pump! 15))
(defn button! [down?] (core/inject-button! 0x110 down?) (pump! 25))

(defn copied!
  "What Cmd+C (roder's Ctrl+Insert) copies; :nothing when it leaves the clipboard alone."
  []
  (let [pr (p/process ["wl-copy" "NOTHING"] {:extra-env env :out (str rt "/wl-copy.out") :err (str rt "/wl-copy.out")})]
    ;; wl-copy leaves a server behind that holds the selection: wait for the parent only.
    (pump-until! #(not (.isAlive (:proc pr))) 3000))
  (pump! 100)
  (core/inject-key! 2 110 true)
  (core/inject-key! 2 110 false)
  (let [paste #(run-cmd ["wl-paste" "--no-newline"])]
    (pump-until! #(not= "NOTHING" (paste)) 700)
    (let [s (paste)] (if (= "NOTHING" s) :nothing s))))

(defn clicks! [slot size cell n]
  ;; Past the double-click time, so earlier clicks do not count.
  (pump! 600)
  (point! slot size cell)
  (dotimes [_ n] (button! true) (button! false)))

(defn drag! [slot size [c0 row] c1]
  (pump! 600)
  (point! slot size [c0 row])
  (button! true)
  (doseq [c (if (< c0 c1) (range (inc c0) (inc c1)) (range (dec c0) (dec c1) -1))] (point! slot size [c row]))
  (button! false)
  (copied!))

(defn check-pane
  "{gesture [copied wanted]} for pane ID, or {:row ...} when no row copies the line."
  [id [_ rows :as size]]
  (let [s (slot id)
        focus (ctl "pair.focus" (str id))
        _ (pump! 200)
        whole (fn [row] (clicks! s size [2 row] 3) (copied!))
        seen (atom #{})
        found (some (fn [row] (let [t (whole row)] (swap! seen conj t) (when (and (string? t) (str/includes? t line)) [row t]))) (range (min rows 12)))]
    (say "pane" id size "slot" (select-keys s [:x :y :w :h]) "row and text:" (pr-str found) focus)
    (if-not found
      {:row [@seen line]}
      (let [[row text] found
            ;; Triple-click copies from column 0, so an index in the text is a column.
            word (second (str/split line #" "))
            c0 (str/index-of text word)
            c1 (+ c0 (count word) -1)]
        {:drag [(drag! s size [c0 row] c1) word]
         :across [(drag! s size [(+ c0 2) row] (+ c1 3)) (subs text (+ c0 2) (+ c1 4))]
         :backwards [(drag! s size [c1 row] c0) word]
         :word [(do (clicks! s size [(+ c0 3) row] 2) (copied!)) word]
         :click [(do (clicks! s size [(+ c0 3) row] 1) (copied!)) :nothing]}))))

(defn shot!
  "The screen now, as {:w :h :px} with :px its RGB bytes."
  []
  (let [path (str rt "/shot-" (System/nanoTime) ".ppm")]
    (core/screenshot! path)
    (core/render-now!)
    (pump-until! #(fs/exists? path) 3000)
    (pump! 150)
    (let [bs (fs/read-all-bytes path)
          [_ w h] (re-find #"^P6\s+(\d+)\s+(\d+)\s+255\s" (String. bs 0 32 "ISO-8859-1"))
          [w h] (map parse-long [w h])]
      {:w w :h h :px bs :off (- (alength bs) (* 3 w h))})))

(defn changed
  "How far in from the left, top, right and bottom of SLOT the first line is that
  shots A and B do not share, in screen pixels; nil past 80."
  [{:keys [x y w h]} a b]
  (let [scale (nth (core/output-size) 2)
        [x0 y0 x1 y1] (map #(Math/round (* (double scale) %)) [x y (+ x w) (+ y h)])
        at (fn [s cx cy c] (aget ^bytes (:px s) (+ (:off s) (* 3 (+ cx (* cy (:w s)))) c)))
        ;; Below 8 of 255 is glass blending, not a line.
        lum (fn [s cx cy] (reduce + (map #(bit-and 255 (at s cx cy %)) [0 1 2])))
        differs? (fn [[cx cy]] (> (abs (- (lum a cx cy) (lum b cx cy))) 24))
        ;; Away from the round corners a frame's line crosses every probe.
        cols (range (+ x0 100) (- x1 100) 97)
        rows (range (+ y0 100) (- y1 100) 41)
        most (fn [cells] (> (count (filter differs? cells)) (* 0.8 (count cells))))
        row-on? (fn [cy] (most (map #(vector % cy) cols)))
        col-on? (fn [cx] (most (map #(vector cx %) rows)))
        depth (fn [on? edge step] (some #(when (on? (+ edge (* step %))) %) (range 80)))]
    [(depth col-on? x0 1) (depth row-on? y0 1) (depth col-on? (dec x1) -1) (depth row-on? (dec y1) -1)]))

(defn frame-gaps
  "Pixels between each side of pane ID and the line round it that says it has the
  keys: what giving it the focus, from pane OTHER, draws."
  [id other]
  (let [at (fn [pane] (ctl "pair.focus" (str pane)) (pump! 700) (shot!))]
    (changed (slot id) (at other) (at id))))

(defn key!
  "Key CODE pressed and let go, with MODS held."
  [mods code]
  (core/inject-key! mods code true)
  (pump! 30)
  (core/inject-key! mods code false)
  (pump! 400))

(defn keep-shot!
  "SHOT as NAME.ppm in INBOX_E2E_SHOTS, when that names a directory."
  [shot name]
  (when-let [dir (System/getenv "INBOX_E2E_SHOTS")]
    (fs/create-dirs dir)
    (fs/write-bytes (str dir "/" name ".ppm") (:px shot)))
  shot)

(defn changed-rows
  "The pixel rows of SLOT where shots A and B differ, as [first last], or nil."
  [{:keys [x y w h]} a b]
  (let [scale (nth (core/output-size) 2)
        [x0 y0 x1 y1] (map #(Math/round (* (double scale) %)) [x y (+ x w) (+ y h)])
        at (fn [s cx cy c] (bit-and 255 (aget ^bytes (:px s) (+ (:off s) (* 3 (+ cx (* cy (:w s)))) c))))
        differs? (fn [cy] (some (fn [cx] (some #(> (abs (- (at a cx cy %) (at b cx cy %))) 16) [0 1 2])) (range x0 x1 2)))
        rows (filterv differs? (range y0 y1 2))]
    (when (seq rows) [(first rows) (peek rows)])))

(defn visual
  "V in pane ID of ROWS rows, then Escape: {:rows [n want] :after [rows want]}.
  Only the selected line's rows may change, and none once it is let go."
  [id rows]
  (ctl "pair.focus" (str id))
  (pump! 700)
  (let [s (slot id)
        name (str "pane-" id)
        before (keep-shot! (shot!) (str name "-1-before"))
        _ (key! 1 47)
        during (keep-shot! (shot!) (str name "-2-selected"))
        _ (key! 0 1)
        after (keep-shot! (shot!) (str name "-3-after"))
        [a z] (changed-rows s before during)
        cell (* (nth (core/output-size) 2) (/ (- (:h s) 16.0) rows))]
    {:rows [(if a (long (Math/ceil (/ (- z a) cell))) :unchanged) 1]
     :after [(changed-rows s before after) nil]}))

(def kaj (p/process [kaj-bin "server"] {:extra-env env :out (str rt "/kaj.out") :err (str rt "/kaj.err")}))
(try
  (assert (pump-until! tab 8000) "kaj starts with a tab")
  (let [owner (:id (tab))
        b64 #(.encodeToString (java.util.Base64/getEncoder) (.getBytes ^String %))]
    (ctl "input" (str owner) (b64 (str "exec " tern-bin "\r")))
    (assert (pump-until! #(let [t (tab)] (and (= "native_sgtg2" (:mode t)) (pos? (or (:pair_id t) 0)))) 20000)
            "the Inbox draws in two native panes")
    (pump! 2000)
    (let [t (tab)
          pair (:pair_id t)
          gaps {:thread (frame-gaps owner pair) :list (frame-gaps pair owner)}
          _ (doseq [[pane sides] gaps] (say pane "focus line, px from the pane's left, top, right and bottom:" (pr-str sides)))
          visuals {:thread (visual owner (:rows t)) :list (visual pair (:pair_rows t))}
          ;; INBOX_E2E=frame leaves out the selecting, which takes most of the time.
          got (when-not (= "frame" (System/getenv "INBOX_E2E"))
                {:thread (check-pane owner [(:cols t) (:rows t)])
                 :list (check-pane pair [(:cols t) (:pair_rows t)])})
          bad (concat (for [[pane gs] visuals [g [have want]] gs :when (not= have want)] [pane :visual g])
                      (for [[pane gs] got [g [have want]] gs :when (not= have want)] [pane g])
                      (for [[pane sides] gaps :when (not (every? #(and % (<= % 1)) sides))] [pane :frame]))]
      (doseq [[pane gs] visuals [g [have want]] gs] (say pane "V" g (pr-str have) "want" (pr-str want)))
      (doseq [[pane gs] got [g [have want]] gs] (say pane g "copied" (pr-str have) "want" (pr-str want)))
      (println (if (empty? bad) "INBOX-SELECT-E2E OK" (str "INBOX-SELECT-E2E FAILED: " (pr-str (vec bad)))))))
  (catch Throwable e
    (println "INBOX-SELECT-E2E FAILED:" (ex-message e))
    (println "status" (ctl "status"))
    (println (slurp (str rt "/kaj.err"))))
  (finally (p/destroy-tree kaj)
           ;; Kaj writes its checkpoint as it exits: wait, then remove the scratch dir.
           (pump-until! #(not (.isAlive (:proc kaj))) 5000)
           (fs/delete-tree rt)))
