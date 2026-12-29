(ns bygg
  "A live view of a running guix or bazel build: what is active and for how long,
  what is done where, and how much came from a cache. docs/bygg.html explains it.

  step, frame and summary are pure; watch! owns the child, the terminal and the log."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str])
  (:import (java.io BufferedReader InputStreamReader)
           (java.time LocalDateTime)
           (java.time.format DateTimeFormatter)
           (java.util.concurrent LinkedBlockingQueue TimeUnit)))

(def initial
  {:active {} :done {} :planned {:build #{} :fetch #{}}
   :bar nil :sampled {:hit 0 :ran 0} :processes nil
   :listing nil :in-bar? false :bar-seen #{} :recent [] :anon 0})

(def ^:private recent-lines 20)

(defn strip-cursor
  "LINE without the sequences that move the cursor or erase; colours stay."
  [line]
  (str/replace line #"\x1b\[[0-9;?]*[A-Za-ln-z]" ""))

(defn parts
  "What LINE shows between its carriage returns, which readLine may leave in it."
  [line]
  (if (str/includes? line "\r") (remove str/blank? (str/split line #"\r")) [line]))

(defn strip-ansi [line] (str/replace line #"\x1b\[[0-9;?]*[A-Za-z]" ""))

;; Names

(def ^:private drv #"/gnu/store/[0-9a-z]{32}-\S+?\.drv")

(defn- store-name [path]
  (-> path (str/replace #"^/gnu/store/[0-9a-z]{32}-" "") (str/replace #"\.drv$" "")))

(defn- build-kind
  "A source derivation only downloads, though Guix reports it as a build."
  [path]
  (if (re-find #"(\.(tar(\.\w+)?|t[gbx]z2?|zip|patch|diff|crate|gem|whl|jar|git)|-checkout)$" (store-name path)) :fetch :build))

(defn- short-host [host] (first (str/split host #"\.")))

;; Lines to events

(defn- parse-action
  "One action of Bazel's progress bar: its description, then perhaps what it
  downloads, then seconds and strategies."
  [text]
  (let [text (str/replace text #"^\[\w+\] " "")
        [_ desc secs strategies] (re-matches #"(.*?); (\d+)s ?(.*)" text)
        desc (or desc (str/replace text #"; starting$" ""))
        [label download] (str/split desc #"; Downloading " 2)
        strategies (set (remove str/blank? (str/split (or strategies "") #",\s*")))]
    {:label label
     :secs (some-> secs parse-long)
     :kind (if (or download (re-find #"^(Fetching|Downloading) " label)) :fetch :build)
     :remote? (contains? strategies "remote-cache")
     :ran? (boolean (seq (disj strategies "remote-cache" "disk-cache")))}))

(defn- parse-processes [text]
  (into {} (for [[_ n what] (re-seq #"(\d[\d,]*) ([^,.]+)" text)]
             [what (parse-long (str/replace n "," ""))])))

(def ^:private hooks
  "Guix's name for each profile hook that it announces in words, which is also its
  derivation's name: hook-message in guix/status.scm."
  {"building directory of Info manuals..." "info-dir"
   "building GHC package cache..." "ghc-package-cache"
   "building CA certificate bundle..." "ca-certificate-bundle"
   "listing Emacs sub-directories..." "emacs-subdirs"
   "generating GdkPixbuf loaders cache..." "gdk-pixbuf-loaders-cache-file"
   "generating GLib schema cache..." "glib-schemas"
   "creating GTK+ icon theme cache..." "gtk-icon-themes"
   "building cache files for GTK+ input methods..." "gtk-im-modules"
   "building XDG desktop file cache..." "xdg-desktop-database"
   "building XDG MIME database..." "xdg-mime-database"
   "building fonts directory..." "fonts-dir"
   "building TeX Live font maps..." "texlive-font-maps"
   "building database for manual pages..." "manual-database"
   "building package cache..." "package-cache"})

(def ^:private rules
  [[#"The following (?:derivations?|grafts?|profile hooks?) (?:will|would) be (?:built|made):" (fn [_] [:list :build])]
   [#"(?:[\d.,]+ \S+|The following files?) (?:will|would) be downloaded:" (fn [_] [:list :fetch])]
   [#"The following builds? (?:is|are) still in progress:" (fn [_] [:list :ignore])]
   [#" {2,3}(/gnu/store/\S+)" (fn [[_ path]] [:listed path])]
   [(re-pattern (str "building (" drv ")\\.\\.\\.")) (fn [[_ d]] [:start (build-kind d) d])]
   [#"substituting (/gnu/store/\S+?)\.\.\." (fn [[_ path]] [:start :fetch path])]
   [#"downloading from \S+/nar/(?:\w+/)?([0-9a-z]{32}-\S+) \.\.\." (fn [[_ base]] [:download (str "/gnu/store/" base)])]
   [#"\.+| \S+ .*(?: transferred|\d%)" (fn [_] [:progress])]
   [#"applying \d+ grafts? for (\S+) \.\.\." (fn [[_ n]] [:start-unnamed (str "graft:" n) {:drv-name n}])]
   [#"building profile with \d+ packages?\.\.\." (fn [_] [:start-unnamed "profile" {:drv-name "profile" :guess? true}])]
   [#"running profile hook of type '(.*)'\.\.\." (fn [[_ hook]] [:start-unnamed hook {:drv-name hook :guess? true}])]
   [(re-pattern (str/join "|" (map #(java.util.regex.Pattern/quote %) (keys hooks))))
    (fn [[text]] (let [hook (hooks text)] [:start-unnamed hook {:drv-name hook}]))]
   [(re-pattern (str "offloading build of (" drv ") to '(.+)'")) (fn [[_ d host]] [:host d (short-host host)])]
   [(re-pattern (str "offloading '(" drv ")' to '(.+)'\\.\\.\\.")) (fn [[_ d host]] [:host d (short-host host)])]
   [(re-pattern (str "successfully built (" drv ")")) (fn [[_ d]] [:end d true])]
   [#"substitution of (/gnu/store/\S+) complete" (fn [[_ path]] [:end path true])]
   [#"substitution of (/gnu/store/\S+) failed" (fn [[_ path]] [:end path false])]
   [(re-pattern (str "build of (" drv ") failed")) (fn [[_ d]] [:end d false])]
   [#"starting phase `(.+)'" (fn [[_ phase]] [:phase phase])]
   [#"(?:substitute: )*(?:looking for substitutes on|updating substitutes from) .*" (fn [_] [:redraw])]
   [#"registering \d+ items.*" (fn [_] [:redraw])]
   [#"substitute: (?:looking up .*)?" (fn [_] [:noise])]
   [#"guix offload: sending .*|process \d+ acquired build slot .*|normalized load on machine .*|waiting for locks or build slots\.\.\." (fn [_] [:noise])]
   [#"(?:exporting path|importing file or directory|found valid signature for|done with offloaded|retrieving \d+ store items?) .*" (fn [_] [:noise])]
   [#"(\[[\d,]+ / [\d,]+\](?: \d+ / \d+ tests?(?:, \d+ failed)?(?=;|$))?)(?:;?\s+(.*))?"
    (fn [[text counts more]]
      (if (or (nil? more) (re-matches #"(?:\d+ actions?\b|no actions running|checking cached actions).*" more))
        [:bar (str/replace text #"; last test: .*" "") nil]
        [:bar counts more]))]
   [#"(?:Analyzing|Loading|Computing main repo mapping|Waiting for remote cache):.*" (fn [[text]] [:bar text nil])]
   [#"INFO: ([\d,]+ process(?:es)?: .*)\." (fn [[_ text]] [:processes (parse-processes (second (str/split text #": " 2)))])]
   [#"INFO:\s*" (fn [_] [:redraw])]
   ;; Guix's own builder code prints this at the start of every package build.
   [#"WARNING: \(guile-user\): imported module \(guix build utils\) overrides core binding `delete'" (fn [_] [:noise])]
   [#"(?:switch|make(?:\[\d+\])?|guix [\w-]+|hint|error|warning|ERROR|WARNING|FAILED|INFO): .*" (fn [_] [:message])]
   [#"View build log at '.*'\." (fn [_] [:message])]])

(defn parse
  "The event a LINE of a build's output is, or nil for a line of its own."
  [line]
  (some (fn [[re f]] (when-let [m (re-matches re line)] (f (if (string? m) [m] m)))) rules))

;; State

(defn- start [state now key item]
  (update state :active (fn [active] (if (active key) active (assoc active key (merge {:start now} item))))))

(defn- end [state now key ok?]
  (if-let [{:keys [start] :as item} (get-in state [:active key])]
    (-> state
        (update :active dissoc key)
        (assoc-in [:done key] (-> item (dissoc :start :phase) (assoc :ms (- now start) :ok? ok?))))
    state))

(defn- claim-unnamed
  "Guix prints a graft, a profile or a hook by what it does, and its derivation
  only once built: give KEY the oldest one of its name. A profile, or a hook that
  Guix has no words for, may have a derivation of any name (the EFI bootloader's
  has), so without a match the oldest of those is it. With several at once that can
  swap their times and results, but each is still counted and gone."
  [{:keys [active] :as state} key]
  (let [unnamed (sort-by first (filter #(vector? (first %)) active))
        [k item] (or (first (filter #(= (store-name key) (:drv-name (second %))) unnamed))
                     (first (filter #(:guess? (second %)) unnamed)))]
    (if (and k (not (active key)))
      (-> state (update :active dissoc k) (assoc-in [:active key] item))
      state)))

(defn- finish-action [state now key]
  (let [{:keys [ran? remote?]} (get-in state [:active key])]
    (cond-> (end state now key true)
      ran? (update-in [:sampled :ran] inc)
      (and remote? (not ran?)) (update-in [:sampled :hit] inc))))

(defn- see-action
  "An action in Bazel's bar. The seconds Bazel gives date its start; when they
  say it began well after the one known by this label, that one has ended."
  [state now text]
  (let [{:keys [label secs kind remote? ran?]} (parse-action text)
        began (- now (* 1000 (or secs 0)))
        known (get-in state [:active label])
        state (if (and known secs (> began (+ (:start known) 2000))) (finish-action state now label) state)]
    (-> state
        (start began label {:name label :tool :bazel})
        (update-in [:active label] #(-> % (assoc :kind kind) (update :ran? (fn [r] (or r ran?)))
                                        (update :remote? (fn [r] (or r remote?)))))
        (update :bar-seen conj label))))

(defn- close-bar
  "The bar just read is complete, so what it no longer names has ended."
  [{:keys [active bar bar-seen] :as state} now]
  (if bar
    (reduce (fn [s [k item]] (if (and (= :bazel (:tool item)) (not (bar-seen k))) (finish-action s now k) s))
            (assoc state :bar-seen #{}) active)
    state))

(defn- guix-active [state] (remove #(= :bazel (:tool (val %))) (:active state)))

(defn- on-event [state now [type a b :as event]]
  (case type
    :list (assoc state :listing a)
    :listed (case (:listing state)
              :build (update-in state [:planned (build-kind a)] conj a)
              :fetch (update-in state [:planned :fetch] conj a)
              state)
    :start (start (cond-> state (seq (guix-active state)) (update :active update-vals #(dissoc % :phase)))
                  now b {:kind a :name (store-name b)})
    :start-unnamed (-> state (update :anon inc) (start now [(:anon state)] (merge {:kind :build :name a} b)))
    :download (cond-> (assoc state :download a)
                (not (get-in state [:done a])) (start now a {:kind :fetch :name (store-name a)}))
    :progress (let [{:keys [download]} state]
                (assoc (reduce #(end %1 now %2 true) state (remove #{download} (map key (guix-active state)))) :sole download))
    :host (if (get-in state [:active a]) (assoc-in state [:active a :host] b) state)
    :end (let [state (-> state (claim-unnamed a) (end now a b))]
           (cond-> state (and b (empty? (guix-active state))) (assoc :recent [])))
    :phase (let [builds (filter #(= :build (:kind (val %))) (guix-active state))]
             (if (= 1 (count builds)) (assoc-in state [:active (key (first builds)) :phase] a) state))
    :bar (cond-> (assoc (close-bar state now) :bar a :in-bar? true)
           b (see-action now b))
    :processes (assoc state :processes a)
    state))

(defn- sole-download?
  "Whether progress just read is Guix's own: it shows how far a download is only
  while that is its one job. A build may print dots too."
  [{:keys [active download] :as state}]
  (and (active download) (every? #(and (string? (key %)) (not (str/ends-with? (key %) ".drv"))) (guix-active state))))

(defn step
  "STATE after LINE arrived at NOW (ms), and :show, :hide or :redraw: whether
  LINE belongs on screen, only in the log, or in neither. LINE keeps its escapes:
  one that only moved the cursor is no blank line."
  [state now line]
  (let [text (str/replace (strip-ansi line) #"^\.+(?=[a-z])" "")
        action (when (:in-bar? state) (second (re-matches #" {4}(\S.*)" text)))
        event (when-not action (parse text))
        [type _ ok? :as event] (when-not (and (= :progress (first event)) (not (sole-download? state))) event)
        sole (:sole state)
        state (dissoc state :sole)]
    (cond
      (and sole (= "" line)) [(end state now sole true) :hide]
      (and (str/blank? text) (or (:in-bar? state) (not= line text))) [state :redraw]
      action [(cond-> state (not (str/starts-with? action "currently loading")) (see-action now action)) :redraw]
      event (let [listing? (#{:list :listed} type)
                  state (cond-> (assoc state :in-bar? false) (not listing?) (assoc :listing nil))]
              [(on-event state now event)
               (cond (#{:bar :redraw} type) :redraw
                     (or (#{:message :processes} type) (and (= :end type) (not ok?))) :show
                     :else :hide)])
      ;; With a Guix build active, an unknown line is most likely its output.
      (seq (guix-active state)) [(-> state (assoc :in-bar? false :listing nil)
                                     (update :recent #(vec (take-last recent-lines (conj % line)))))
                                 :hide]
      :else [(assoc state :in-bar? false :listing nil) :show])))

(defn finish
  "STATE once the build has exited: Bazel names no action it finished last."
  [state now]
  (close-bar (assoc state :bar-seen #{}) now))

;; Views

(defn duration [ms]
  (let [s (quot ms 1000)]
    (cond (< ms 10000) (format "%.1fs" (/ ms 1000.0))
          (< s 60) (str s "s")
          (< s 3600) (format "%dm%02ds" (quot s 60) (rem s 60))
          :else (format "%dh%02dm" (quot s 3600) (rem (quot s 60) 60)))))

(defn- fit [s n] (if (<= (count s) n) s (str (subs s 0 (max 0 (dec n))) "…")))

(defn- colour [code s] (str "\u001b[" code "m" s "\u001b[0m"))

(defn cache-rate
  "How much of what reached bazel-remote it had. Bazel asks its disk cache first,
  so disk hits never reach it. Until Bazel gives its totals this counts the actions
  its bar happened to name."
  [{:keys [processes sampled]}]
  (let [remote (get processes "remote cache hit" 0)
        ran (reduce + (vals (dissoc processes "remote cache hit" "disk cache hit" "action cache hit" "internal")))
        [hit total about] (if processes [remote (+ remote ran) ""] [(:hit sampled) (+ (:hit sampled) (:ran sampled)) "~"])]
    (when (pos? total) {:hit hit :total total :text (str about (Math/round (/ (* 100.0 hit) total)) "%")})))

(defn- guix-counts [state]
  (let [done (remove #(= :bazel (:tool %)) (vals (:done state)))
        built (filter #(and (:ok? %) (= :build (:kind %))) done)]
    {:built (count built)
     :fetched (count (filter #(and (:ok? %) (= :fetch (:kind %))) done))
     :failed (count (remove :ok? done))
     :hosts (into (sorted-map) (frequencies (map #(or (:host %) "local") built)))}))

(defn- slowest [state now n]
  (->> (concat (vals (:done state)) (map #(assoc % :ms (- now (:start %))) (vals (:active state))))
       (filter #(>= (:ms %) 1000))
       (sort-by (juxt (comp - :ms) :name))
       (take n)))

(defn- split-text [hosts] (str/join ", " (map (fn [[h n]] (str h " " n)) hosts)))

(defn- status-text [state now began]
  (let [{:keys [built fetched failed]} (guix-counts state)
        on (frequencies (map #(or (:host %) "local") (filter #(= :build (:kind %)) (vals (into {} (guix-active state))))))
        {:keys [hosts]} (guix-counts state)
        of (fn [n kind] (let [total (count (get-in state [:planned kind]))] (if (< n total) (str n "/" total) (str n))))]
    (str/join " · "
              (remove nil?
                      [(duration (- now began))
                       (:bar state)
                       (when (or (pos? built) (seq (get-in state [:planned :build])) (seq on)) (str "built " (of built :build)))
                       (when (or (pos? fetched) (seq (get-in state [:planned :fetch]))) (str "fetched " (of fetched :fetch)))
                       (when (or (seq hosts) (seq on)) (split-text (merge-with + hosts (into (sorted-map) on))))
                       (when (pos? failed) (str failed " failed"))
                       (when-let [{:keys [text]} (cache-rate state)] (str "bazel-remote " text))]))))

(defn frame
  "The live view, at most ROWS lines of at most WIDTH columns, or none while
  nothing is active, which leaves the screen to a sudo prompt."
  [state now began width rows]
  (if (or (and (empty? (:active state)) (nil? (:bar state))) (< rows 1))
    []
    (let [running (sort-by (juxt :start :name) (filter #(> (- now (:start %)) 1000) (vals (:active state))))
          slow (slowest state now 3)
          extra (if (and (seq slow) (>= rows 6)) 2 1)
          room (max 0 (- rows extra))
          shown (if (> (count running) room) (take (dec room) running) running)
          hidden (- (count running) (count shown))]
      (-> (vec (for [{:keys [kind name start host phase ran?] :as item} shown
                     :let [time (format "%7s " (duration (- now start)))
                           verb (cond (= :fetch kind) "↓ fetch " (and (= :bazel (:tool item)) (not ran?)) "? cache " :else "▶ build ")
                           place (str (when phase (str " " phase)) (when-not (= :bazel (:tool item)) (when (= :build kind) (str " @" (or host "local")))))
                           line (fit (str time verb name place) width)]]
                 (colour (if (= :fetch kind) "36" "33") line)))
          (cond-> (and (pos? hidden) (pos? room)) (conj (colour "2" (fit (str "        … " hidden " more") width))))
          (cond-> (= 2 extra) (conj (colour "2" (fit (str "slowest " (str/join ", " (map #(str (fit (:name %) 40) " " (duration (:ms %))) slow))) width))))
          (conj (colour "1" (fit (status-text state now began) width)))))))

(defn summary
  "What to leave on screen once the build has exited with EXIT."
  [state now began exit log]
  (let [{:keys [built fetched failed hosts]} (guix-counts state)
        {:keys [hit total text]} (when (:processes state) (cache-rate state))
        disk (get-in state [:processes "disk cache hit"] 0)
        slow (slowest state now 5)]
    (-> [(str (if (zero? exit) (colour "32" "ok") (colour "31" (str "exit " exit))) " in " (duration (- now began))
              (when (pos? built) (str " · built " built " (" (split-text hosts) ")"))
              (when (pos? fetched) (str " · fetched " fetched))
              (when (pos? failed) (str " · " failed " failed"))
              (when text (str " · bazel-remote " text " (" hit " of " total ")"))
              (when (pos? disk) (str " · disk cache " disk)))]
        (into (for [{:keys [name ms host tool kind ok?]} slow]
                (str (format "%7s " (duration ms)) name
                     (when (and (= :build kind) (not= :bazel tool)) (str " @" (or host "local")))
                     (case ok? true "" false " failed" " unfinished"))))
        (conj (str "log " log)))))

;; Terminal

(defn repaint
  "The bytes that replace the DRAWN lines of the last frame with SHOWN, which
  scrolls away for good, and then LINES. Autowrap is off for the frame, so a wide
  character cannot make a line take two rows."
  [drawn shown lines]
  (str "\u001b[?2026h"
       (when (pos? drawn) (str "\r" (when (> drawn 1) (str "\u001b[" (dec drawn) "A")) "\u001b[J"))
       (apply str (map #(str % "\r\n") shown))
       (when (seq lines) (str "\u001b[?7l" (str/join "\r\n" lines) "\u001b[?7h"))
       "\u001b[?2026l"))

(defn- tty? [fd] (zero? (:exit @(p/process {:in :inherit :out :inherit :err :inherit} "test" "-t" (str fd)))))

(defn- tty-size []
  (let [{:keys [out]} (p/sh ["sh" "-c" "stty size </dev/tty 2>/dev/null"])
        [h w] (map parse-long (re-seq #"\d+" (str out)))]
    (if (and h w (pos? h) (pos? w)) [w h] [80 24])))

(defn- on-signal! [sig f]
  (sun.misc.Signal/handle (sun.misc.Signal. sig)
                          (reify sun.misc.SignalHandler (handle [_ _] (f)))))

;; Running

(def ^:private bazel-builds #{"build" "test" "coverage"})

(defn- bazel-verb [argv]
  (when (= "bazel" (fs/file-name (first argv)))
    (first (keep-indexed (fn [i a] (when (and (pos? i) (not (str/starts-with? a "-"))) i)) argv))))

(defn live?
  "Whether ARGV is worth a live view. Another bazel verb prints for a person or
  runs their program on this terminal."
  [argv]
  (if (= "bazel" (fs/file-name (first argv)))
    (boolean (some-> (bazel-verb argv) argv bazel-builds))
    true))

(defn with-flags
  "ARGV, with Bazel told to draw its bar into a pipe. The flags come first after
  the verb, so the person's own win."
  [argv]
  (if-let [i (bazel-verb argv)]
    (vec (concat (take (inc i) argv)
                 ["--curses=yes" "--color=yes" "--terminal_columns=400" "--ui_actions_shown=32"]
                 (drop (inc i) argv)))
    argv))

(def ^:private logs-kept 20)

(defn- log-name
  "What ARGV runs: the script, when its first word is only an interpreter."
  [[program script]]
  (fs/file-name (if (and script (#{"snabb" "bb"} (fs/file-name program))) script program)))

(defn- open-log! [argv]
  (let [dir (fs/path (or (System/getenv "XDG_STATE_HOME") (fs/path (fs/home) ".local/state")) "bygg")
        stamp (.format (LocalDateTime/now) (DateTimeFormatter/ofPattern "yyyyMMdd-HHmmss-SSS"))]
    (fs/create-dirs dir)
    (run! fs/delete-if-exists (drop (dec logs-kept) (reverse (sort (map str (fs/glob dir "*.log"))))))
    (str (fs/path dir (str stamp "-" (log-name argv) "-" (.pid (java.lang.ProcessHandle/current)) ".log")))))

(defn- pump! [^LinkedBlockingQueue queue stream in]
  (future
    (try (with-open [r (BufferedReader. (InputStreamReader. in "UTF-8"))]
           (loop [] (when-let [line (.readLine r)] (run! #(.put queue [stream %]) (parts line)) (recur))))
         (catch java.io.IOException _ nil)
         (finally (.put queue [:eof])))))

(defn- copy! [^LinkedBlockingQueue queue in]
  (future
    (try (let [buf (byte-array 65536)]
           (loop [] (let [n (.read in buf)]
                      (when (pos? n) (.write System/out buf 0 n) (.flush System/out) (recur)))))
         (catch java.io.IOException _ nil)
         (finally (.put queue [:eof])))))

(defn watch!
  "Run ARGV under a live view on stderr and return its exit code. VERBOSE? also
  scrolls the full log past above the view."
  [argv {:keys [verbose?]}]
  (let [clock #(quot (System/nanoTime) 1000000)
        began (clock)
        log (open-log! argv)
        queue (LinkedBlockingQueue.)
        size (atom (tty-size))
        stdout-tty? (tty? 1)
        proc (p/process {:cmd (with-flags argv) :in :inherit :out :stream :err :stream})
        child (:proc proc)]
    ;; Ctrl-C reaches the child too: wait for how it ends instead of leaving first.
    (on-signal! "INT" (fn []))
    (doseq [sig ["TERM" "HUP"]] (on-signal! sig #(.destroy child)))
    (on-signal! "WINCH" #(reset! size (tty-size)))
    (pump! queue :err (:err proc))
    (if stdout-tty? (pump! queue :out (:out proc)) (copy! queue (:out proc)))
    (with-open [w (clojure.java.io/writer log)]
      (loop [state initial, shown [], drawn 0, painted began, open 2]
        (let [now (clock)
              due? (>= (- now painted) 100)
              [stream line] (when-not due? (.poll queue (max 1 (- 100 (- now painted))) TimeUnit/MILLISECONDS))
              ;; A daemon the child leaves behind holds the pipes open past its exit.
              over? (and due? (.isEmpty queue) (or (zero? open) (not (.isAlive child))))]
          (cond
            over?
            (let [exit (:exit @proc)
                  state (finish state now)
                  tail (when-not (or (zero? exit) verbose?) (:recent state))]
              (.print System/err (repaint drawn (concat shown tail (summary state now began exit log)) []))
              (.flush System/err)
              exit)

            due?
            (let [[w h] @size
                  lines (frame state now began w (min 14 (quot h 2)))]
              (when (or (seq shown) (seq lines) (pos? drawn))
                (.print System/err (repaint drawn shown lines))
                (.flush System/err))
              (recur state [] (count lines) now open))

            (= :eof stream) (recur state shown drawn painted (dec open))

            line
            (let [clean (strip-cursor line)
                  [state where] (if (= :out stream) [state :show] (step state now line))]
              (when-not (= :redraw where) (.write w (str (strip-ansi clean) "\n")) (.flush w))
              (recur state (cond-> shown (or (= :show where) (and verbose? (= :hide where))) (conj clean)) drawn painted open))

            :else (recur state shown drawn painted open)))))))

(def usage "usage: bygg [--plain|--verbose] COMMAND ARG...

Runs COMMAND (guix, bazel build, make switch) under a live view of its builds, and
exits as it does. --plain (or BYGG=0, or no terminal on stderr) runs it as it is;
--verbose scrolls the whole log past above the view.")

(defn -main [& args]
  (let [[flags argv] (split-with #(str/starts-with? % "-") args)
        flags (set flags)
        argv (vec argv)]
    (cond
      (or (flags "--help") (flags "-h")) (println usage)
      (or (empty? argv) (seq (disj flags "--plain" "--verbose")))
      (do (binding [*out* *err*] (println usage)) (System/exit 2))
      (not (fs/which (first argv)))
      (do (binding [*out* *err*] (println (str "bygg: " (first argv) ": command not found"))) (System/exit 127))
      (or (flags "--plain") (= "0" (System/getenv "BYGG")) (= "dumb" (System/getenv "TERM")) (not (live? argv)) (not (tty? 2)))
      (p/exec {:cmd argv})
      :else (System/exit (watch! argv {:verbose? (contains? flags "--verbose")})))))
