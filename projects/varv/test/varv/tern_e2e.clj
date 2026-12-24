(ns varv.tern-e2e
  "End to end: Tern's varv module against a real controller in a temp root.
  Tern runs on a pseudo-terminal (script(1)); a small screen model reads what
  it draws, so each step types keys and waits for text, as a person would.

    bb test:tern-e2e [--keep]

  Steps: answer an ask with a pick and s; write to the Router, which the
  controller queues as [tern]; open a Worker's transcript and watch lines
  appended to its messages.jsonl appear; open a doc from the Docs list (a
  stub view records the path); show an image (the Kitty graphics command
  and its placeholder cells). The Router's transcript shows [routed …] lines
  and a reply's paths and URLs with nothing attached; the Router's and a
  Worker's tool call and result show as frames with no #+begin_ or #+end_
  line (T284, on the display too). The Router and Worker views keep their input box at the bottom while output streams in, and a
  view scrolled up stays put; with --display, Tern in foot on the hidden
  test display shows the same (a probe in its init.clj reports its windows),
  and Alt+k and Alt+j typed there page the Router from its box (T283).
  The Inbox is the selected thread over the thread list, list-rows high:
  any move in the list shows the thread it lands on and the list
  scrolls to keep it in view, on the pty and on the display. A thread's last
  message wider than the window wraps to it, a path whole on one row, and on
  the display no line of the thread pane runs past its window (T270)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.hermetic :as hermetic]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def ^:private inside-var "VARV_TERN_E2E_ROOT")
(def ^:private varv-dir (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def rows 40)
(def cols 160)

;;; A screen: enough of a VT100 for Tern's output (cursor moves, clears,
;;; scrolled regions, colours ignored) plus the Kitty graphics commands it sends.

(defn screen [] (atom {:grid (vec (repeat rows (vec (repeat cols \space)))) :r 0 :c 0 :apc []}))

(defn- put [s cp]
  (let [{:keys [r c]} s]
    (cond
      ;; A combining mark (the image placeholder's row and column) joins the cell before.
      (re-matches #"\p{Mn}" (String. (Character/toChars (int cp)))) s
      (>= c cols) s
      :else (-> s (assoc-in [:grid (min r (dec rows)) c] (String. (Character/toChars cp))) (update :c inc)))))

(defn- scroll
  "Screen state S with its scroll region moved N rows up, or down when N is
  negative, blank rows coming in."
  [{[top end] :region :or {top 0 end rows} :as s} n]
  (let [blank (vec (repeat cols \space))
        k (min (abs n) (- end top))
        kept (if (pos? n) (subvec (:grid s) (+ top k) end) (subvec (:grid s) top (- end k)))
        gap (repeat k blank)]
    (assoc s :grid (vec (concat (subvec (:grid s) 0 top) (if (pos? n) (concat kept gap) (concat gap kept)) (subvec (:grid s) end))))))

(defn- csi [s params final]
  (let [ns (mapv #(or (parse-long %) 0) (str/split params #";"))
        n1 (max 1 (get ns 0 1))]
    (case final
      \H (assoc s :r (dec (max 1 (get ns 0 1))) :c (dec (max 1 (get ns 1 1))))
      \J (if (#{2 3} (get ns 0 0)) (assoc s :grid (vec (repeat rows (vec (repeat cols \space))))) s)
      \K (update-in s [:grid (min (:r s) (dec rows))] (fn [row] (into (subvec row 0 (min cols (:c s))) (repeat (- cols (min cols (:c s))) \space))))
      \A (update s :r #(max 0 (- % n1)))
      \B (update s :r #(min (dec rows) (+ % n1)))
      \C (update s :c #(min (dec cols) (+ % n1)))
      \D (update s :c #(max 0 (- % n1)))
      \G (assoc s :c (dec n1))
      ;; Tern scrolls a window's rows in a region of their own, then resets it.
      \r (assoc s :r 0 :c 0 :region [(dec n1) (if (pos? (get ns 1 0)) (min rows (get ns 1)) rows)])
      \S (scroll s n1)
      \T (scroll s (- n1))
      s)))

(defn feed
  "Screen state S after the terminal output TEXT. An escape sequence that a
  read cut short waits in :pending for the rest."
  [s ^String more]
  (let [text (str (:pending s) more)
        n (.length text)
        wait (fn [s i] (assoc s :pending (subs text i)))]
    (loop [s (dissoc s :pending) i 0]
      (if (>= i n)
        s
        (let [ch (.charAt text i)]
          (cond
            (= ch \u001b)
            (let [nx (when (< (inc i) n) (.charAt text (inc i)))]
              (case nx
                nil (wait s i)
                \[ (let [j (loop [j (+ i 2)] (if (and (< j n) (not (<= 0x40 (int (.charAt text j)) 0x7e))) (recur (inc j)) j))]
                     (if (>= j n) (wait s i) (recur (csi s (str/replace (subs text (+ i 2) j) #"[?> ]" "") (.charAt text j)) (inc j))))
                (\_ \]) (if-let [end (or (str/index-of text "\u001b\\" i) (when (= nx \]) (str/index-of text "\u0007" i)))]
                          (recur (if (= nx \_) (update s :apc conj (subs text (+ i 2) end)) s)
                                 (if (= \u0007 (.charAt text end)) (inc end) (+ end 2)))
                          (wait s i))
                (recur s (+ i 2))))
            (= ch \return) (recur (assoc s :c 0) (inc i))
            (= ch \newline) (recur (update s :r #(min (dec rows) (inc %))) (inc i))
            (= ch \backspace) (recur (update s :c #(max 0 (dec %))) (inc i))
            (< (int ch) 32) (recur s (inc i))
            :else (let [cp (.codePointAt text i)] (recur (put s cp) (+ i (Character/charCount cp))))))))))

(defn text [s] (str/join "\n" (map #(str/trimr (apply str %)) (:grid @s))))

;;; Tern on a pty.

(defn start-tern!
  "Tern with ENV on a pty of rows x cols: {:proc :screen :in}."
  [tern env]
  (let [scr (screen)
        proc (p/process {:env env :in :stream :out :stream :err :inherit}
                        "script" "-qfec" (str "stty rows " rows " cols " cols "; exec " tern) "/dev/null")
        out (:out proc)]
    (future
      (let [buf (byte-array 65536)]
        (loop [pending (byte-array 0)]
          (let [k (.read out buf)]
            (when (pos? k)
              (let [bs (byte-array (+ (alength pending) k))
                    _ (System/arraycopy pending 0 bs 0 (alength pending))
                    _ (System/arraycopy buf 0 bs (alength pending) k)
                    ;; Keep an incomplete UTF-8 sequence for the next read.
                    cut (loop [j (alength bs) back 0]
                          (if (or (zero? j) (> back 3)) (alength bs)
                              (let [b (bit-and 0xff (aget bs (dec j)))]
                                (cond (< b 0x80) (alength bs)
                                      (>= b 0xc0) (let [need (cond (>= b 0xf0) 4 (>= b 0xe0) 3 :else 2)]
                                                    (if (> need (inc back)) (dec j) (alength bs)))
                                      :else (recur (dec j) (inc back))))))]
                (swap! scr feed (String. bs 0 cut "UTF-8"))
                (recur (java.util.Arrays/copyOfRange bs cut (alength bs)))))))))
    {:proc proc :screen scr :in (:in proc)}))

(defn type! [{:keys [in]} s]
  (.write in (.getBytes ^String s "UTF-8"))
  (.flush in)
  (Thread/sleep 150))

(defn wait-for
  "Wait up to MS for (PRED screen-text); the text, or throw with the screen."
  [{:keys [screen]} what pred & {:keys [ms] :or {ms 15000}}]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop []
      (let [t (text screen)]
        (cond (pred t) t
              (> (System/currentTimeMillis) end) (throw (ex-info (str "timed out waiting for " what "\n" t) {:screen t}))
              :else (do (Thread/sleep 100) (recur)))))))

(defn has [re] #(re-find re %))

(defn row-of
  "The screen row (0-based) of the last line matching RE in TEXT, or nil."
  [text re]
  (last (keep-indexed #(when (re-find re %2) %1) (str/split-lines text))))

(def ^:private probe-init
  "Tern's init.clj: every 200 ms, its windows (named by buffer), the current
  buffer's name and text, the mode, the Inbox's list and thread, and every
  message to TERN_PROBE. varv's views have no mode line and echo no message
  (T426), so the screen names neither a window nor what a key reported."
  (pr-str '(tern.api/every! :e2e/probe 200
             (fn []
               (let [names (into {} (map (juxt :handle :name)) (tern.core/buffers))
                     st @tern.mod.varv/inbox]
                 (spit (System/getenv "TERN_PROBE")
                       (pr-str {:windows (mapv (fn [w] (assoc w :name (names (:buffer w)))) (tern.core/windows))
                                :current (:name (tern.core/current-buffer))
                                :mode (tern.core/mode)
                                :text (tern.core/text 0 (tern.core/buf-len))
                                :messages (mapv :text @tern.api/message-log)
                                :list-ids (:list-ids st)
                                :shown (:thread-shown st)
                                ;; T270: whether each buffer wraps, and the thread pane's lines.
                                :wrap (into {} (map (juxt :name :wrap)) (tern.core/buffers))
                                :thread-view (:thread-view st)})))))))

(defn- read-probe
  "What probe-init last wrote whole to FILE (a read can meet it half
  written), or nil."
  [file]
  (loop [k 0]
    (or (when (fs/exists? file) (try (edn/read-string (slurp file)) (catch Exception _ nil)))
        (when (< k 40) (Thread/sleep 50) (recur (inc k))))))

(defn- win
  "The window of PROBE that shows buffer NAME, or nil."
  [probe name]
  (some #(when (= name (:name %)) %) (:windows probe)))

(defn split-view
  "The Inbox's split, its windows as PROBE has them and their rows as the
  screen TEXT shows them: :list and :thread, the windows; :rows, the thread
  ids the list shows, in order; :shown, the thread the pane over it names in
  its header."
  [probe text]
  (let [ls (vec (str/split text #"\n" -1))
        list (win probe "*varv threads*")
        thread (win probe "*varv thread*")
        rows-of (fn [{:keys [y h] :or {y 0 h 0}}] (->> ls (drop y) (take h)))]
    {:list list
     :thread thread
     :rows (vec (keep #(second (re-find #"^\s*\S?\S (T\d+)\s" %)) (rows-of list)))
     :shown (some #(second (re-find #"^\s*\* \S+ (T\d+)\s" %)) (rows-of thread))}))

(defn input-at-bottom
  "A predicate on the screen: the composer (*varv write* in the probe FILE)
  is the bottom window, down to the command line, and NEWEST, the latest
  output, shows above the box, so the view followed it. With DRAFT, the box
  still holds it."
  [file newest & [draft]]
  (fn [t]
    (let [{:keys [y h]} (win (read-probe file) "*varv write*")
          out (row-of t newest)
          d (when draft (row-of t (re-pattern (java.util.regex.Pattern/quote draft))))]
      (and y out (= (+ y h) (dec rows)) (< out y)
           (or (nil? draft) (and d (<= y d) (< d (+ y h))))))))

(defn until
  "Wait up to MS for (PRED); its value, or throw naming WHAT."
  [what pred & {:keys [ms] :or {ms 10000}}]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop []
      (or (pred)
          (if (> (System/currentTimeMillis) end)
            (throw (ex-info (str "timed out waiting for " what) {}))
            (do (Thread/sleep 100) (recur)))))))

;;; The controller and what it shows.

(defn png
  "A W x H RGB PNG of a red-to-blue gradient, as bytes."
  [w h]
  (let [chunk (fn [^String type ^bytes data]
                (let [out (java.io.ByteArrayOutputStream.)
                      tb (.getBytes type "US-ASCII")
                      crc (doto (java.util.zip.CRC32.) (.update tb) (.update data))
                      int4 (fn [n] (.write out (byte-array (map #(unchecked-byte (bit-shift-right n %)) [24 16 8 0]))))]
                  (int4 (alength data)) (.write out tb) (.write out data) (int4 (.getValue crc))
                  (.toByteArray out)))
        ihdr (byte-array (map unchecked-byte [0 0 0 w 0 0 0 h 8 2 0 0 0]))
        raw (byte-array (for [y (range h) b (cons 0 (mapcat (fn [x] [(quot (* 255 x) w) 60 (quot (* 255 y) h)]) (range w)))] (unchecked-byte b)))
        ;; zlib with stored blocks: bb has no Deflater, and a PNG need not be small.
        idat (let [out (java.io.ByteArrayOutputStream.)
                   n (alength raw)
                   [a b] (reduce (fn [[a b] x] (let [a (mod (+ a (bit-and 0xff x)) 65521)] [a (mod (+ b a) 65521)])) [1 0] raw)]
               (.write out (byte-array (map unchecked-byte [0x78 0x01])))
               (doseq [off (range 0 n 65535)
                       :let [len (min 65535 (- n off))]]
                 (.write out (byte-array (map unchecked-byte [(if (>= (+ off len) n) 1 0)
                                                              (bit-and len 0xff) (bit-shift-right len 8)
                                                              (bit-and (bit-not len) 0xff) (bit-and (bit-shift-right (bit-not len) 8) 0xff)])))
                 (.write out raw off len))
               (.write out (byte-array (map #(unchecked-byte (bit-shift-right (bit-or (bit-shift-left b 16) a) %)) [24 16 8 0])))
               (.toByteArray out))
        out (java.io.ByteArrayOutputStream.)]
    (.write out (byte-array (map unchecked-byte [0x89 0x50 0x4e 0x47 0x0d 0x0a 0x1a 0x0a])))
    (doseq [c [(chunk "IHDR" ihdr) (chunk "IDAT" idat) (chunk "IEND" (byte-array 0))]] (.write out ^bytes c))
    (.toByteArray out)))

(defn- jsonl! [file msgs]
  (fs/create-dirs (fs/parent file))
  (spit (str file) (str/join (map #(str (json/generate-string %) "\n") msgs)) :append true))

(defn- controller!
  "A controller on ROOT with a stub launch, a Router and one Worker with an
  open ask: {:dir :conversations :stop :worker-call :state}."
  [root]
  (let [dir (str (fs/path root ".local" "share" "varv" "super"))
        conversations (str (fs/path root ".local" "share" "varv" "conversations"))
        tokens (atom {})
        opens (atom {})
        c ((requiring-resolve 'varv.super/start!)
           {:dir dir :conversations conversations :scan-ms 50
            :launch {:workspace! (fn [_ w] (str (fs/create-dirs (fs/path root "ws" (str (:thread w) "-" (:generation w))))))
                     :open! (fn [spec] (swap! tokens assoc (:conversation spec) (:token spec)) (swap! opens update (:conversation spec) (fnil inc 0)) "buf")
                     :land! (fn [_] {:landed nil}) :retire! (constantly nil) :release! (constantly nil)}})
        call (requiring-resolve 'varv.super.client/call!)
        owner (fn [cmd args] (let [r (call dir {:command cmd :args args})] (when (:error r) (throw (ex-info (pr-str r) r))) (:ok r)))]
    (owner :register-router! {:conversation "router"})
    (let [t (owner :thread! {:title "Tern e2e thread about larch"})
          w (owner :start-worker! {:thread t :workflow :investigation :brief "e2e" :repo root})
          worker-call (fn [cmd args] (call dir {:token (get @tokens (str "super-" (:id w))) :command cmd :args args}))]
      (worker-call :ask! {:kind :question :text "q001 ship the larch?" :stopped true
                          :options [{:id "y" :label "Yes"} {:id "n" :label "No"}] :recommended "y"})
      {:dir dir :conversations conversations :thread t :worker (:id w) :conversation (:conversation w)
       :owner owner :worker-call worker-call :state (:state c) :c c :tokens tokens :opens opens
       :new-thread! (fn [title]
                      ;; Another thread with a Worker: {:thread :worker :conversation :call}.
                      (let [t (owner :thread! {:title title})
                            w (owner :start-worker! {:thread t :workflow :investigation :brief "e2e" :repo root})]
                        {:thread t :worker (:id w) :conversation (:conversation w)
                         :call (fn [cmd args]
                                 (let [r (call dir {:token (get @tokens (str "super-" (:id w))) :command cmd :args args})]
                                   (when (:error r) (throw (ex-info (pr-str r) r)))
                                   (:ok r)))}))
       :stop #((requiring-resolve 'varv.super/stop!) c)})))

(defn- tool-call [id code]
  {:role "assistant" :content "" :tool_calls [{:id id :type "function" :function {:name "clojure" :arguments (json/generate-string {:code code})}}]})

(defn framed?
  "Whether TEXT, a transcript's screen or buffer, shows a tool call and its
  result as frames and no line opens or closes an org block (#+begin_src,
  #+end_result, ...) after the gutter (T284)."
  [text]
  (boolean (and (re-find #"(?m)^\s*\d*\s*╭─ clojure$" text) (re-find #"(?m)^\s*\d*\s*╭─ result$" text)
                (not (re-find #"(?m)^\s*\d*\s*#\+(?i:begin|end)_" text)))))

(defn- seed!
  "Transcripts, a doc, an image and a stub view in ROOT."
  [root {:keys [conversations conversation thread worker]}]
  (jsonl! (fs/path conversations "router" "messages.jsonl")
          [{:role "user" :content "[Mail 0000000001-o1] [phone] what is open?"}
           (tool-call "call-r1" "(super-threads)")
           {:role "tool" :tool_call_id "call-r1" :content "T1 waits on you\n* not a heading"}
           {:role "assistant" :content (str "T1 waits on you. Its plan is in\n/tmp/tern-e2e-plan.html\nand the run is at\nhttps://example.org/run/1\n")}])
  (jsonl! (fs/path conversations conversation "messages.jsonl")
          [{:role "user" :content (str "[routed to " thread " " worker " from tern] look at the larch first")}
           (tool-call "call-w1" "(read-lines \"larch.org\")")
           {:role "tool" :tool_call_id "call-w1" :content "larch: 12 m"}
           {:role "assistant" :content "Reading the larch notes."}])
  (let [docs (fs/create-dirs (fs/path root ".local" "state" "varv" "workflows" "run-1" "evidence"))]
    (spit (str (fs/path docs "tern-e2e-doc.html"))
          "<!doctype html><html><head><title>Tern e2e doc</title><meta name=\"description\" content=\"A doc the e2e opens\"><meta name=\"varv-doc\" content=\"T1\"></head><body>e2e</body></html>"))
  (let [b (fs/create-dirs (fs/path root "images" "2026-11-29" "batch-1"))]
    (fs/write-bytes (fs/path b "larch.png") (png 64 64))
    (spit (str (fs/path b "larch.edn")) (pr-str {:prompt "a larch at dawn"})))
  (let [bin (fs/create-dirs (fs/path root ".local" "bin"))]
    ;; view records the doc it opens, rex-jjui the workspace or --close.
    (doseq [[stub out] [["view" "viewed.txt"] ["rex-jjui" "jjui.txt"]]
            :let [f (fs/path bin stub)]]
      (spit (str f) (str "#!/bin/sh\necho \"$@\" >> " (fs/path root out) "\n"))
      (fs/set-posix-file-permissions f "rwxr-xr-x"))))

;;; The steps.

(defn- step [results what f]
  (let [t0 (System/currentTimeMillis)
        r (try (f) {:ok true} (catch Throwable e {:ok false :error (ex-message e)}))]
    (println (if (:ok r) "ok  " "FAIL") what (str "(" (- (System/currentTimeMillis) t0) " ms)"))
    (when-not (:ok r) (println (:error r)))
    (swap! results conj (assoc r :step what))))

(defn- display-shot!
  "Tern on the Images view in foot on a test display of its own, then a
  screenshot, root/display.png, for a person or a model to look at. foot has no
  Kitty graphics, so only the pty step checks that Tern sends the image."
  [root env]
  (let [td (fn [& xs] (apply p/shell {:out :string :err :string :continue true} "test-display" "--name" "tern-e2e" "--size" "1400x900" xs))
        shot (str (fs/path root "display.png"))
        envs (for [[k v] (-> env (assoc "TERN_VARV" "images") (dissoc "TERM")) :when (re-matches #"[A-Z_]+" k)] (str k "=" v))]
    (td "start")
    (try
      (let [term (apply p/process {:out :discard :err :discard}
                        "test-display" "--name" "tern-e2e" "exec" "--" "foot" "--config=/dev/null" "--"
                        "env" "-i" (concat envs [(or (System/getenv "VARV_TERN") "tern")]))]
        (Thread/sleep 6000)
        (td "exec" "--" "grim" shot)
        (p/destroy-tree term))
      (finally (td "stop")))
    (when-not (fs/exists? shot) (throw (ex-info "no screenshot" {})))
    (println "screenshot:" shot)))

(defn chat-layout?
  "PROBE (what probe-init writes) shows the Router as a chat: the input box
  is the bottom window, list-rows high, under the transcript, whose last
  line is its bottom row with the cursor on it, so it follows what comes."
  [{:keys [windows] :as probe}]
  (let [box (win probe "*varv write*")
        tr (win probe "*varv Router*")
        bottom (apply max (map #(+ (:y %) (:h %)) windows))]
    (and box tr (= 10 (:h box)) (= bottom (+ (:y box) (:h box))) (= (:y box) (+ (:y tr) (:h tr)))
         (= (:line tr) (:last tr)) (= (:last tr) (+ (:top tr) (:h tr) -1)))))

(defn- display-router!
  "The Router in Tern in foot on a hidden test display (T200), as a person
  sees it: a draft typed into the box with wtype while output streams into
  the transcript. probe-init reports Tern's windows, so the step fails unless
  the box stays the bottom window and the transcript shows its newest line,
  and unless its buffer shows the seeded tool call and result as frames with
  no #+begin_ or #+end_ line; root/router.png is the screenshot."
  [root env conversations]
  (let [td (fn [& xs] (apply p/shell {:out :string :err :string :continue true} "test-display" "--name" "tern-e2e-router" "--size" "1400x900" xs))
        probe (str (fs/path root "probe.edn"))
        init (fs/path root ".config" "tern" "init.clj")
        shot (str (fs/path root "router.png"))
        router (fs/path conversations "router" "messages.jsonl")
        read-probe #(read-probe probe)
        envs (for [[k v] (-> env (assoc "TERN_VARV" "router" "TERN_PROBE" probe) (dissoc "TERM")) :when (re-matches #"[A-Z_]+" k)] (str k "=" v))]
    (fs/create-dirs (fs/parent init))
    (spit (str init) probe-init)
    (td "start")
    (try
      (let [term (apply p/process {:out :discard :err :discard}
                        "test-display" "--name" "tern-e2e-router" "exec" "--" "foot" "--config=/dev/null" "--"
                        "env" "-i" (concat envs [(or (System/getenv "VARV_TERN") "tern")]))]
        (try
          (until "Tern's Router with its box" #(some (fn [w] (= "*varv write*" (:name w))) (:windows (read-probe))) :ms 20000)
          (until "the Router's call and result as frames, no #+begin_ or #+end_ line"
                 #(let [r (read-probe)] (and (= "*varv Router*" (:current r)) (framed? (:text r)))))
          ;; i into the box; wtype can lose the first key while foot takes its keymap, so again until it lands.
          (until "i to reach the box"
                 #(or (= "*varv write*" (:current (read-probe)))
                      (do (td "exec" "--" "wtype" "-s" "300" "i") (Thread/sleep 600) (= "*varv write*" (:current (read-probe)))))
                 :ms 15000)
          (td "exec" "--" "wtype" "-s" "300" "-d" "10" "a draft on the display")
          (until "the draft in the box" #(let [r (read-probe)] (and (= "*varv write*" (:current r)) (= "a draft on the display" (:text r)))))
          (let [router-last #(:last (some (fn [w] (when (= "*varv Router*" (:name w)) w)) (:windows (read-probe))))
                l0 (router-last)]
            (doseq [[from to] [[0 20] [20 60]]]
             (jsonl! router (for [i (range from to)] {:role "assistant" :content (str "Display stream line " i ".")}))
             (Thread/sleep 700))
            (until "the box at the bottom and the transcript at its end"
                   #(and (chat-layout? (read-probe)) (>= (router-last) (+ l0 60)))))
          (when-not (= "a draft on the display" (:text (read-probe)))
            (throw (ex-info "the streamed output touched the draft" {})))
          (td "exec" "--" "grim" shot)
          ;; Alt+k and Alt+j through foot page the transcript from the box,
          ;; in insert and then normal state, as the Emacs composer's M-k and
          ;; M-j did (T283); the box keeps the cursor and the draft, and paging
          ;; down to the end makes the transcript follow again.
          (let [router-top #(:top (some (fn [w] (when (= "*varv Router*" (:name w)) w)) (:windows (read-probe))))
                alt! (fn [k] (td "exec" "--" "wtype" "-M" "alt" k "-m" "alt"))
                in-box? #(let [r (read-probe)] (and (= "*varv write*" (:current r)) (= "a draft on the display" (:text r))))]
            (doseq [state ["insert" "normal"]]
              ;; wtype can lose the key while foot takes its keymap: Escape until the probe says normal.
              (when (= state "normal")
                (until "Escape to normal state in the box"
                       #(or (= :normal (:mode (read-probe)))
                            (do (td "exec" "--" "wtype" "-s" "300" "-k" "Escape") (Thread/sleep 600) (= :normal (:mode (read-probe)))))
                       :ms 8000))
              (let [t0 (router-top)]
                (until (str "Alt+k in " state " state to page the Router up from the box")
                       #(or (and (< (router-top) t0) (in-box?))
                            (do (alt! "k") (Thread/sleep 600) (and (< (router-top) t0) (in-box?))))
                       :ms 8000)
                (until (str "Alt+j in " state " state to page it down to its end, the draft kept")
                       #(or (and (chat-layout? (read-probe)) (in-box?))
                            (do (alt! "j") (Thread/sleep 600) (and (chat-layout? (read-probe)) (in-box?))))
                       :ms 8000)))
            ;; Ctrl+k and Ctrl+j through foot move from the box up to the
            ;; transcript and back down (T297), in normal and then insert
            ;; state. foot sends Ctrl+j as LF, which Tern read as Enter;
            ;; and in insert the box comes back in insert, the draft kept.
            (let [ctrl! (fn [k] (td "exec" "--" "wtype" "-M" "ctrl" k "-m" "ctrl"))
                  on-router? #(= "*varv Router*" (:current (read-probe)))]
              (doseq [state ["normal" "insert"]]
                (when (= state "insert")
                  (until "A for insert in the box"
                         #(or (= :insert (:mode (read-probe)))
                              (do (td "exec" "--" "wtype" "-s" "300" "A") (Thread/sleep 600) (= :insert (:mode (read-probe)))))
                         :ms 8000))
                (until (str "Ctrl+k in " state " state to move up from the box to the Router")
                       #(or (on-router?) (do (ctrl! "k") (Thread/sleep 600) (on-router?)))
                       :ms 8000)
                (until (str "Ctrl+j in " state " state to move back down to the box, the draft kept")
                       #(or (and (in-box?) (= (keyword state) (:mode (read-probe))))
                            (do (ctrl! "j") (Thread/sleep 600) (and (in-box?) (= (keyword state) (:mode (read-probe))))))
                       :ms 8000))
              (td "exec" "--" "wtype" "-s" "300" "!")
              (until "typing in the box goes on after the draft"
                     #(= "a draft on the display!" (:text (read-probe))))))
          (finally (p/destroy-tree term))))
      (finally (td "stop") (fs/delete-if-exists init)))
    (println "screenshot:" shot)))

(defn- display-inbox!
  "The Inbox in Tern in foot on a hidden test display (T200), with
  (tern.mod.varv/list-rows! 12) in init.clj: the list is the bottom window,
  12 rows, the selected thread the rest over it, and j with wtype walks the
  list with the thread over it following the cursor and the cursor's row
  in view, and r there marks the selected thread read. root/inbox.png is
  the screenshot."
  [root env {:keys [owner state]}]
  (let [td (fn [& xs] (apply p/shell {:out :string :err :string :continue true} "test-display" "--name" "tern-e2e-inbox" "--size" "1400x900" xs))
        probe (str (fs/path root "probe-inbox.edn"))
        init (fs/path root ".config" "tern" "init.clj")
        shot (str (fs/path root "inbox.png"))
        read-probe #(read-probe probe)
        envs (for [[k v] (-> env (assoc "TERN_VARV" "inbox" "TERN_PROBE" probe) (dissoc "TERM")) :when (re-matches #"[A-Z_]+" k)] (str k "=" v))]
    (fs/create-dirs (fs/parent init))
    (spit (str init) (str "(tern.mod.varv/list-rows! 12)\n" probe-init))
    (td "start")
    (try
      (let [term (apply p/process {:out :discard :err :discard}
                        "test-display" "--name" "tern-e2e-inbox" "exec" "--" "foot" "--config=/dev/null" "--"
                        "env" "-i" (concat envs [(or (System/getenv "VARV_TERN") "tern")]))
            ;; The thread on the list's cursor line shows, and that line is in view.
            followed? (fn [r] (let [l (win r "*varv threads*")
                                    id (get (:list-ids r) (:line l))]
                                (and l (string? id) (= id (:shown r))
                                     (<= (:top l) (:line l) (+ (:top l) (:h l) -1)))))
            ;; T270: no line of the thread pane runs past its window: it wraps, or fits.
            ;; The hazel's last message is wider than any window here: wide says its
            ;; pane was checked with the message's both ends in it, so the check bites.
            hazel (some (fn [[id t]] (when (str/includes? (:title t) "wrap on hazel") id)) (:threads @state))
            wide (atom false)
            fits! (fn []
                    (when (= hazel (:shown (read-probe)))
                      (until "the hazel's last message, both ends"
                             #(let [text (str/join "\n" (:thread-view (read-probe)))]
                                (and (str/includes? text "wrapword00") (str/includes? text "wrapword51"))))
                      (reset! wide true))
                    (let [r (read-probe)
                          t (win r "*varv thread*")
                          widest (reduce max 0 (map count (:thread-view r)))]
                      (when (and (> widest (:w t)) (not (get-in r [:wrap "*varv thread*"])))
                        (throw (ex-info (str "a line of " widest " cells in a window " (:w t) " wide does not wrap: " (:shown r)) {})))))]
        (try
          (until "Tern's Inbox with its threads" #(let [r (read-probe)] (and (win r "*varv thread*") (< 12 (count (filter string? (:list-ids r)))))) :ms 20000)
          (let [r (read-probe)
                l (win r "*varv threads*")
                t (win r "*varv thread*")
                bottom (apply max (map #(+ (:y %) (:h %)) (:windows r)))]
            (fits!)
            (when-not (and (= 0 (:y t)) (= 12 (:h l)) (= (:y l) (:h t)) (= bottom (+ (:y l) (:h l))) (= (:w l) (:w t)))
              (throw (ex-info (str "not the thread over the list, 12 rows: " (pr-str (:windows r))) {}))))
          ;; Down the list with j to its last thread, one key at a time: after each the
          ;; thread under the cursor shows. wtype can lose a key while foot takes its
          ;; keymap, so a j that moved nothing is typed again.
          (let [ids (:list-ids (read-probe))
                last-thread (last (keep-indexed #(when (string? %2) %1) ids))
                line #(:line (win (read-probe) "*varv threads*"))]
            (loop [k 0]
              (let [at (line)]
                (when (and (< at last-thread) (< k 80))
                  (td "exec" "--" "wtype" "j")
                  (try (until (str "j from line " at) #(let [r (read-probe)] (and (> (:line (win r "*varv threads*")) at) (followed? r))) :ms 1500)
                       (catch clojure.lang.ExceptionInfo _ nil))
                  (fits!)
                  (recur (inc k)))))
            (until "the last thread to show" #(let [r (read-probe)] (and (= last-thread (:line (win r "*varv threads*"))) (followed? r))))
            (let [r (read-probe) l (win r "*varv threads*")]
              (when-not (pos? (:top l))
                (throw (ex-info (str "the list did not scroll: " (pr-str l)) {}))))
            (when-not @wide
              (throw (ex-info "the list never came to the hazel's long message, so wrap went unchecked" {}))))
          ;; r in the list marks the selected thread read (T302): read! false makes it
          ;; unread, then r typed with wtype, again if foot lost it, reads it.
          (let [r (read-probe)
                id (get (:list-ids r) (:line (win r "*varv threads*")))
                unread? #((requiring-resolve 'varv.super.model/unread?) (get-in @state [:threads id]))]
            (owner :read! {:threads [id] :read false})
            (until "read! false to make it unread" unread?)
            (until "r in the list to mark it read"
                   #(or (not (unread?)) (do (td "exec" "--" "wtype" "-s" "300" "r") (Thread/sleep 600) (not (unread?))))
                   :ms 8000))
          (td "exec" "--" "grim" shot)
          (finally (p/destroy-tree term))))
      (finally (td "stop") (fs/delete-if-exists init)))
    (println "screenshot:" shot)))

(defn- run! [root args]
  (let [{:keys [thread worker conversations owner state stop c opens tokens new-thread!] :as ctl} (controller! root)
        results (atom [])
        probe (str (fs/path root "probe-pty.edn"))
        init (fs/path root ".config" "tern" "init.clj")
        ;; The newest message, which varv's views keep off the screen, matches RE.
        said (fn [re] (fn [_] (re-find re (str (peek (:messages (read-probe probe)))))))
        in-box? (fn [_] (= "*varv write*" (:current (read-probe probe))))]
    (try
      (seed! root ctl)
      (fs/create-dirs (fs/parent init))
      (spit (str init) probe-init)
      (let [env (merge (hermetic/env) (hermetic/dirs root)
                       {"TERM" "xterm-256color" "TERN_VARV" "inbox" "SHELL" "/bin/sh" "TERN_PROBE" probe
                        "TERN_VARV_SRC" (str (fs/path varv-dir "src"))
                        "VARV_IMAGE_DIR" (str (fs/path root "images"))
                        "TERN_LEADER" "/dev/null"
                        "PATH" (str (fs/path root ".local" "bin") ":" (System/getenv "PATH"))})
            tern (start-tern! (or (System/getenv "VARV_TERN") "tern") env)
            ex! (fn [cmd] (type! tern "\u001b") (type! tern (str ":" cmd "\r")))]
        (try
          (step results "the Inbox lists the thread and shows its ask"
                #(wait-for tern "the ask" (has #"q001 ship the larch\?")))
          (step results "[routed …] and the reply's path and URL show, nothing attached"
                #(do (ex! "varv-router")
                     (wait-for tern "the Router" (has #"(?m)^\s*\d*\s+/tmp/tern-e2e-plan\.html$"))
                     (wait-for tern "the URL" (has #"(?m)^\s*\d*\s+https://example\.org/run/1$"))))
          (step results "the Router's tool call and result show as frames, no #+begin_ or #+end_ line"
                #(wait-for tern "the frames" framed? :ms 5000))
          (step results "what you write to the Router is queued as [tern]"
                #(do (type! tern "i")
                     (wait-for tern "the composer" (said #"To the Router"))
                     (wait-for tern "the cursor in the box" in-box?)
                     (type! tern "hello from tern")
                     (type! tern "\u000e")
                     (wait-for tern "sent" (said #"sent to the Router"))
                     (let [said (some (fn [row] (re-find #"\[tern\] hello from tern" (str row))) (vals (:outbox @state)))]
                       (when-not said (throw (ex-info (str "no [tern] row in the outbox: " (pr-str (:outbox @state))) {}))))))
          (step results "T1 ... from the Router's composer steers the Worker"
                ;; As a chat, the box kept the cursor after the send.
                #(do (wait-for tern "the box at the bottom" (input-at-bottom probe #"https://example\.org/run/1"))
                     (type! tern (str thread " check the roots too"))
                     (type! tern "\u000e")
                     (wait-for tern "sent" (said (re-pattern (str "sent to " worker " about " thread))))))
          (step results "a message the controller refuses stays in the box, and says why"
                ;; T265: "T99 ..." with no T99 was refused, and the box had already emptied.
                #(do (type! tern "T99 about no thread")
                     (type! tern "\u000e")
                     (wait-for tern "the refusal" (has #"no thread T99"))
                     (wait-for tern "the draft back in the box" (input-at-bottom probe #"https://example\.org/run/1" "T99 about no thread") :ms 3000)
                     (type! tern "\u0003\u000b")
                     (wait-for tern "the box emptied" (complement (has #"T99 about no thread")) :ms 3000)))
          (step results "the Router's input stays at the bottom while output streams in, and a scrolled-up view stays put"
                #(let [router (fs/path conversations "router" "messages.jsonl")
                       stream! (fn [from to] (jsonl! router (for [i (range from to)] {:role "assistant" :content (str "Router stream line " i ".")})))
                       newest (fn [i] (re-pattern (str "Router stream line " i "[.]")))]
                   (type! tern "a draft in the box")
                   (doseq [[from to] [[0 10] [10 30] [30 70]]]
                     (stream! from to)
                     (wait-for tern (str "line " (dec to) " above the box")
                               (input-at-bottom probe (newest (dec to)) "a draft in the box") :ms 5000))
                   ;; Up into the transcript and to its top: new output leaves it there.
                   (type! tern "\u001b")
                   (type! tern "\u000b")
                   (type! tern "gg")
                   (wait-for tern "the top" (has #"\A\s*Router\n"))
                   (stream! 70 72)
                   (Thread/sleep 1500)
                   (let [t (text (:screen tern))]
                     (when (or (re-find (newest 71) t) (not (re-find #"\A\s*Router\n" t)))
                       (throw (ex-info (str "a scrolled-up view moved\n" t) {})))
                     (let [{:keys [y h]} (win (read-probe probe) "*varv write*")]
                       (when-not (and y (= (+ y h) (dec rows)))
                         (throw (ex-info (str "the box left the bottom\n" t) {})))))
                   ;; G: at the end again, so it follows once more.
                   (type! tern "G")
                   (stream! 72 74)
                   (wait-for tern "following again" (input-at-bottom probe (newest 73) "a draft in the box") :ms 5000)))
          (step results "a Worker's transcript shows its tool call and result as frames and follows its messages.jsonl"
                #(do (ex! "varv-inbox")
                     (wait-for tern "the Inbox" (has #"q001"))
                     (type! tern "\r")
                     (wait-for tern "the transcript" (has #"Reading the larch notes\."))
                     (wait-for tern "the routed line" (has (re-pattern (str "\\* \\[routed to " thread " " worker " from tern\\] look at the larch first"))))
                     (wait-for tern "the Worker's tool call and result as frames, no #+begin_ or #+end_ line" framed? :ms 5000)
                     (jsonl! (fs/path conversations (str "super-" worker) "messages.jsonl")
                             [{:role "assistant" :content "Streamed line one about the roots."}])
                     (wait-for tern "the first appended line" (has #"Streamed line one about the roots\.") :ms 5000)
                     (jsonl! (fs/path conversations (str "super-" worker) "messages.jsonl")
                             [{:role "assistant" :content "Streamed line two."}])
                     (wait-for tern "the second appended line" (has #"Streamed line two\.") :ms 5000)
                     (wait-for tern "the steer box under the Worker's transcript" (input-at-bottom probe #"Streamed line two\."))
                     (type! tern "i")
                     (wait-for tern "the Worker's composer" (said (re-pattern (str "To " thread "'s Worker"))))
                     (type! tern "\u001b")))
          (step results "an ask is answered with 1 and s"
                #(do (ex! "varv-inbox")
                     (wait-for tern "the Inbox" (has #"q001"))
                     ;; In the thread list, as its header says: 1-9 pick, s sends (T265).
                     (type! tern "1")
                     (wait-for tern "the pick" (has #"<- picked"))
                     (type! tern "s")
                     (wait-for tern "sent" (said (re-pattern (str "sent " thread))))
                     (let [t (owner :thread {:id thread})]
                       (when (some (fn [a] (= :open (:state a))) (:asks t))
                         (throw (ex-info "the ask is still open" {}))))))
          (step results "a doc opens from the Docs list"
                #(do (ex! "varv-docs")
                     (wait-for tern "the doc" (has #"Tern e2e doc"))
                     (type! tern "/tern-e2e-doc\r")
                     (type! tern "\r")
                     (let [f (fs/path root "viewed.txt")
                           end (+ (System/currentTimeMillis) 5000)]
                       (while (and (not (fs/exists? f)) (< (System/currentTimeMillis) end)) (Thread/sleep 100))
                       (when-not (and (fs/exists? f) (str/includes? (slurp (str f)) "tern-e2e-doc.html"))
                         (throw (ex-info "view did not get the doc" {}))))))
          (step results "an image shows: a Kitty graphics command and its placeholder cells"
                #(do (ex! "varv-images")
                     (wait-for tern "the batch" (has #"a larch at dawn"))
                     (wait-for tern "placeholder cells" (has #"\x{10EEEE}"))
                     (when-not (some (fn [a] (and (str/starts-with? a "G") (str/includes? a "a=T"))) (:apc @(:screen tern)))
                       (throw (ex-info (str "no Kitty transmit: " (pr-str (take 3 (:apc @(:screen tern))))) {})))))
          (let [goto! (fn [t ask]
                        ;; As a click on a notification: the running Tern shows the thread at the ask.
                        (when-not ((requiring-resolve 'varv.super.frontend/tern-goto!) t ask)
                          (throw (ex-info "no running Tern took the goto" {}))))
                selected #(:selected ((requiring-resolve 'varv.super.pane/client-state)))
                ask-state (fn [t ask] (some #(when (= ask (:id %)) (:state %)) (:asks (owner :thread {:id t}))))
                tdata (fn [t] (get-in @state [:threads t]))
                unread? #((requiring-resolve 'varv.super.model/unread?) (tdata %))
                yes! (fn [prompt] (wait-for tern "the question" (has prompt)) (type! tern "yes") (type! tern "\r"))]
            (step results "a click lands on the ask, which voice then answers"
                  #(let [{t :thread call :call} (new-thread! "Tern e2e voice thread about oak")
                         ask (identity (call :ask! {:kind :question :text "q002 fell the oak?" :stopped true
                                                    :options [{:id "y" :label "Yes"} {:id "n" :label "No"}]}))]
                     (goto! t ask)
                     (wait-for tern "the oak's ask" (has #"q002 fell the oak\?"))
                     (until "the selection to name the ask" (fn [] (= [t ask] ((juxt :thread :ask) (selected)))))
                     ((requiring-resolve 'varv.super.voice/submit!) "option two, send" :target :selected)
                     (until "the spoken answer" (fn [] (not= :open (ask-state t ask))))
                     (when-not (some (fn [r] (= "n" (get-in r [:picks ask]))) (vals (:replies @state)))
                       (throw (ex-info (str "no reply picks n: " (pr-str (vals (:replies @state)))) {})))))
            (step results "a last message wider than the window wraps to it, its path whole on one row (T270)"
                  ;; Words, then a path that would straddle the right edge (col 160)
                  ;; at its 3-space indent, then more words: unwrapped, the tail is cut.
                  (fn []
                    (let [{t :thread conv :conversation call :call} (new-thread! "Tern e2e wrap on hazel")
                          path "/tmp/tern-e2e-wrap/a-path-long-enough-to-cross-the-window-edge/report.html"
                          words (fn [from to] (map (fn [i] (format "wrapword%02d" i)) (range from to)))
                          msg (str/join " " (concat (words 0 12) [path] (words 12 52)))]
                      (jsonl! (fs/path conversations conv "messages.jsonl") [{:role "assistant" :content msg}])
                      (goto! t (call :ask! {:kind :question :text "q004 trim the hazel?" :stopped true
                                            :options [{:id "y" :label "Yes"}]}))
                      (let [s (wait-for tern "the hazel's last message, every word"
                                        (fn [s] (and (re-find #"Last message from" s)
                                                     (every? (fn [w] (str/includes? s w)) (words 0 52)))))]
                        (when-not (some (fn [row] (str/includes? row path)) (str/split-lines s))
                          (throw (ex-info (str "the path is not whole on one row\n" s) {})))))))
            (step results "m, r, U and M mark threads read and unread"
                  #(let [{t :thread call :call} (new-thread! "Tern e2e read marks on elm")]
                     (until "the new thread to be unread" (fn [] (unread? t)))
                     (goto! t nil)
                     (wait-for tern "the elm" (has #"read marks on elm"))
                     (until "the goto to take the cursor" (fn [] (= t (:thread (selected)))))
                     (type! tern "m")
                     (until "m to mark it read" (fn [] (not (unread? t))))
                     (type! tern "U")
                     (until "U to mark it unread" (fn [] (unread? t)))
                     (type! tern "r")
                     (until "r to mark it read" (fn [] (not (unread? t))))
                     (type! tern "U")
                     (until "U to mark it unread again" (fn [] (unread? t)))
                     (type! tern "M")
                     (until "M to mark all read" (fn [] (not (unread? t))))))
            (step results "A approves the review at its revision"
                  #(let [{t :thread call :call} (new-thread! "Tern e2e review of ash")
                         ask (identity (call :ask! {:kind :review :text "r001 ship the ash?" :revision "rev-ash" :options []}))]
                     (goto! t ask)
                     (wait-for tern "the review" (has #"r001 ship the ash\?"))
                     (until "the cursor on the review" (fn [] (= [t ask] ((juxt :thread :ask) (selected)))))
                     (type! tern "A")
                     (until "the approval" (fn [] (not= :open (ask-state t ask))))
                     (when-not (some (fn [r] (= "rev-ash" (get-in r [:approved ask]))) (vals (:replies @state)))
                       (throw (ex-info "no reply approves rev-ash" {})))))
            (step results "D dismisses the thread's asks, after asking"
                  #(let [{t :thread call :call} (new-thread! "Tern e2e dismiss on rowan")
                         ask (identity (call :ask! {:kind :question :text "q003 prune the rowan?" :stopped true
                                                    :options [{:id "y" :label "Yes"}]}))]
                     (goto! t ask)
                     (wait-for tern "the rowan's ask" (has #"q003 prune the rowan\?"))
                     (until "the cursor on the rowan" (fn [] (= t (:thread (selected)))))
                     (type! tern "D")
                     (yes! #"Dismiss .*'s asks\?")
                     (until "the dismissal" (fn [] (= :dismissed (ask-state t ask))))
                     (wait-for tern "the message" (said (re-pattern (str "dismissed " t))))
                     ;; The dismissed thread left the row the cursor keeps, so a there would archive another.
                     (goto! t nil)
                     (until "the cursor back on the rowan" (fn [] (= t (:thread (selected)))))
                     (type! tern "a")
                     (until "a to archive it" (fn [] (= :archived ((requiring-resolve 'varv.super.model/section) @state (tdata t)))))))
            (step results "x cancels a Worker after asking"
                  #(let [{t :thread w :worker} (new-thread! "Tern e2e cancel on fir")]
                     (goto! t nil)
                     (wait-for tern "the fir" (has #"cancel on fir"))
                     (until "the cursor on the fir" (fn [] (= t (:thread (selected)))))
                     (type! tern "x")
                     (yes! #"Cancel .*'s Worker\?")
                     (until "the cancel" (fn [] (#{:cancelling :cancelled} (get-in @state [:workers w :state]))))))
            (step results "u resumes a Worker whose session ended; J and gJ open and close jjui on its workspace"
                  #(let [{t :thread w :worker conv :conversation} (new-thread! "Tern e2e resume on yew")]
                     (until "the yew's launch" (fn [] (= 1 (get @opens conv))))
                     ;; As a health pass that found no process.
                     ((deref (resolve 'varv.super/run!)) c :controller
                      {:id (str "health-" w) :command :health!
                       :args {:worker w :at (System/currentTimeMillis) :health {:classification :session-ended :process {}}}})
                     (goto! t nil)
                     (wait-for tern "the yew" (has #"resume on yew"))
                     (until "the cursor on the yew" (fn [] (= t (:thread (selected)))))
                     (type! tern "u")
                     (until "the reopened session" (fn [] (= 2 (get @opens conv))))
                     (when-not (some (fn [row] (str/starts-with? (str (:text row)) "[Recovery]")) (vals (:outbox @state)))
                       (throw (ex-info "no [Recovery] message" {})))
                     (type! tern "J")
                     (let [f (str (fs/path root "jjui.txt"))
                           ws (get-in @state [:workers w :workspace])]
                       (until "rex-jjui on the workspace" (fn [] (and (fs/exists? f) (str/includes? (slurp f) (str ws)))))
                       (type! tern "gJ")
                       (until "rex-jjui --close" (fn [] (str/includes? (slurp f) "--close"))))))
            (step results "a thread's mark follows its Worker: one odd health reading keeps ◐, a failed Worker shows ✖, done ✓, and a restart turns either back to ◐ (T395)"
                  #(let [{t :thread w :worker} (new-thread! "Tern e2e restart on elm")
                         mark (fn [g] (has (re-pattern (str g " " t "\\s"))))
                         as-worker (fn [w cmd args]
                                     (let [call (requiring-resolve 'varv.super.client/call!)
                                           r (call (:dir ctl) {:token (get @tokens (str "super-" w)) :command cmd :args args})]
                                       (when (:error r) (throw (ex-info (pr-str r) r)))))
                         restart! (fn [] (:id (owner :start-worker! {:thread t :workflow :investigation :brief "again" :repo root})))]
                     (wait-for tern "the elm working" (mark "◐"))
                     ;; As a health pass that read a job between its files: seen once, not yet trouble.
                     ((deref (resolve 'varv.super/run!)) c :controller
                      {:id (str "health-" w) :command :health!
                       :args {:worker w :at (System/currentTimeMillis)
                              :health {:classification :needs-human :tentative true :process {:pid 1 :start "1"}
                                       :problem "Job j1 can no longer be identified as the process that started it; check it before anything kills or reruns it."}}})
                     (Thread/sleep 1500)
                     (wait-for tern "the elm still working" (mark "◐"))
                     (until "the elm's token" (fn [] (get @tokens (str "super-" w))))
                     (as-worker w :finish-worker! {:worker w :state-after :failed :reason "e2e" :followups []})
                     (wait-for tern "the elm failed" (mark "✖"))
                     (let [w2 (restart!)]
                       (wait-for tern "the elm restarted after ✖" (mark "◐"))
                       (until "the second elm's token" (fn [] (get @tokens (str "super-" w2))))
                       ;; Its real wf run is still active, so only the person can call it done.
                       (owner :finish-worker! {:worker w2 :state-after :done :override "e2e"}))
                     (wait-for tern "the elm done" (mark "✓"))
                     (restart!)
                     (wait-for tern "the elm restarted after ✓" (mark "◐"))))
            (step results "the list is under the thread, 10 rows; j, k, gg and a search drive the thread over it, and the list scrolls to keep it in view"
                  ;; T258 (o4829): enough threads that the list must scroll.
                  #(let [_ (dotimes [i 10] (new-thread! (str "Tern e2e split row " i)))
                         sel (fn [] (:thread (selected)))
                         ;; After a key: the details name the thread the cursor is on, and its row shows.
                         settled (fn [what]
                                   (until what (fn [] (let [{:keys [shown rows]} (split-view (read-probe probe) (text (:screen tern)))]
                                                        (and shown (= shown (sel)) (some #{shown} rows)))))
                                   (sel))]
                     (ex! "varv-inbox")
                     (wait-for tern "the new threads listed" (has #"split row \d"))
                     (wait-for tern "the thread from the top, and the list the ten rows under it down to the command line"
                               (fn [t] (let [{:keys [list thread]} (split-view (read-probe probe) t)]
                                         (and (= [(- rows 11) 10] ((juxt :y :h) list)) (= [0 (- rows 11)] ((juxt :y :h) thread))))))
                     (type! tern "gg")
                     (type! tern "j")
                     (let [first-id (settled "the first thread over the list")
                           seen (loop [seen [first-id] n 0]
                                  (if (= n 20)
                                    seen
                                    (do (type! tern "j")
                                        (let [id (settled (str "j number " (inc n) " to show its thread"))]
                                          (if (= id (peek seen)) seen (recur (conj seen id) (inc n)))))))
                           t (text (:screen tern))]
                       (when (< (count seen) 12)
                         (throw (ex-info (str "j walked only " (count seen) " threads: " seen) {})))
                       ;; At the end of the list, its first thread has scrolled away.
                       (when (some #{first-id} (:rows (split-view (read-probe probe) t)))
                         (throw (ex-info (str "the list did not scroll\n" t) {})))
                       (type! tern "k")
                       (let [up (settled "k to show the thread above")]
                         (when-not (= up (nth seen (- (count seen) 2)))
                           (throw (ex-info (str "k showed " up ", not " (nth seen (- (count seen) 2))) {}))))
                       ;; Any move counts, not only j and k: gg back to the top.
                       (type! tern "gg")
                       (type! tern "j")
                       (when-not (= first-id (settled "gg and j back to the first thread"))
                         (throw (ex-info "gg j did not show the first thread again" {})))
                       ;; A search moves the cursor too: the thread it lands on shows.
                       (type! tern "/split row 3\r")
                       (let [id (settled "a search to show its thread")]
                         (when-not (re-find #"split row 3" (str (some (fn [l] (when (str/includes? l (str id " ")) l)) (str/split-lines (text (:screen tern))))))
                           (throw (ex-info (str "the search showed " id) {})))
                         ;; o into the thread and back: the keys there act on it, the list keeps its rows.
                         (type! tern "o")
                         (until "o into the thread pane" (fn [] (= id (:thread (selected))))))
                       (type! tern "o")
                       (type! tern "k")
                       (settled "k in the list again"))))
            (step results "gn turns notifications off, then on"
                  #(let [f (fs/path root ".local" "state" "varv" "notify.edn")
                         dnd (fn [] (when (fs/exists? f) (:do-not-disturb (edn/read-string (slurp (str f))))))]
                     (type! tern "gn")
                     (wait-for tern "do not disturb" (said #"Do not disturb: varv notifications are off"))
                     (until "notify.edn to say off" (fn [] (true? (dnd))))
                     (type! tern "gn")
                     (wait-for tern "notifications on" (said #"^varv notifications are on"))
                     (until "notify.edn to say on" (fn [] (false? (dnd)))))))
          (finally
            (spit (str (fs/path root "screen.txt")) (text (:screen tern)))
            (p/destroy-tree (:proc tern))))
        (when (some #{"--display"} args)
          (step results "on the hidden display, foot shows the Images view (screenshot)"
                #(display-shot! root env))
          (step results "on the hidden display, the Router shows its tool call and result as frames, no #+begin_ or #+end_ line, its input box stays at the bottom while output streams in, Alt+k and Alt+j page it from the box, and Ctrl+k and Ctrl+j move between the box and the Router in normal and insert state"
                #(display-router! root env conversations))
          (step results "on the hidden display, the Inbox's list is under the thread, list-rows! 12 high, j walks it with the thread over it following, and r marks the selected thread read"
                #(display-inbox! root env ctl))))
      (finally (stop)))
    @results))

(defn- inside! [args]
  (let [root (System/getenv inside-var)
        results (run! root args)
        failed (remove :ok results)]
    (println (count results) "steps," (count failed) "failed; root" root)
    (spit (str (fs/path root "results.edn")) (pr-str results))
    (when (and (empty? failed) (not (some #{"--keep"} args))) (fs/delete-tree root))
    (System/exit (if (empty? failed) 0 1))))

(defn tern-bin
  "The Tern to test: VARV_TERN, else this repo's own build (bazel build
  //projects/tern), since it has the checkout's latest changes before make
  switch installs them, else tern on PATH, else nil."
  []
  (or (System/getenv "VARV_TERN")
      (let [built (fs/path varv-dir ".." ".." "bazel-bin" "projects" "tern" "tern")]
        (when (fs/executable? built) (str (fs/canonicalize built))))
      (some-> (fs/which "tern") str)))

(defn- outside! [args]
  (when-not (tern-bin)
    (binding [*out* *err*]
      (println "varv tern e2e: no Tern to test. Set VARV_TERN, put tern on PATH (make switch installs it), or build it (bazel build //projects/tern)."))
    (System/exit 2))
  (let [root (str (fs/create-temp-dir {:prefix "varv-tern-e2e"}))]
    (apply p/exec {:env (merge (hermetic/env) (hermetic/dirs root) {inside-var root}
                              {"VARV_TERN" (tern-bin)}
                              (let [sqlite (fs/path (System/getProperty "user.home") ".guix-home/profile/lib/libsqlite3.so.0")]
                                (when (fs/exists? sqlite) {"VARV_SQLITE_LIB" (str sqlite)})))
                   :dir varv-dir}
           "snabb" "--config" (str (fs/path varv-dir "bb.edn")) (str "-Duser.home=" root)
           "-m" "varv.tern-e2e" args)))

(defn -main [& args]
  (if (System/getenv inside-var) (inside! args) (outside! args)))
