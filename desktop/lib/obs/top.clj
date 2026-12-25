(ns obs.top
  "obs top: the machine and its processes, refreshed while it shows. `step`
  takes the state and one event to the next state and the effects to run;
  `frame` draws a state as lines of [style text] spans. Both are pure, and the
  terminal and the daemons are only in `run!` and `once!`."
  (:refer-clojure :exclude [run!])
  (:require [babashka.process :as p]
            [clojure.string :as str]
            [obs.facts :as facts]
            [obs.silicon :as silicon])
  (:import [java.util.concurrent LinkedBlockingQueue TimeUnit]))

(def refresh-ms "Rest between samples; each takes the sampler about 1.5 s." 2000)

(def initial
  {:procs [] :sort :pss :group? false :filter "" :mode :normal :sel 0 :sel-key nil :scroll 0
   :paused? false :width 100 :height 32})

;; rows

(def sorts
  {:pss [:pss-mb -] :cpu [:cpu-ms -] :rss [:rss-mb -] :pid [:pid identity]})

(defn grouped
  "PROCS as one row a label, its figures summed and its :pid the lowest."
  [procs]
  (for [[label ps] (group-by :label procs)
        :let [sum (fn [k] (reduce + (map #(or (k %) 0) ps)))]]
    {:label label :pids (vec (sort (map :pid ps))) :pid (apply min (map :pid ps))
     :pss-mb (sum :pss-mb) :rss-mb (sum :rss-mb) :cpu-ms (sum :cpu-ms)}))

(defn matches? [needle {:keys [label pid]}]
  (let [has? #(str/includes? (str/lower-case (str %)) (str/lower-case needle))]
    (or (has? label) (has? pid))))

(defn rows
  "The table's rows: the filter picks processes, then they are grouped and sorted."
  [{:keys [procs group? sort] needle :filter}]
  (let [[k dir] (sorts sort)]
    (->> (filter #(matches? needle %) procs)
         ((if group? grouped identity))
         (sort-by (juxt #(dir (or (k %) 0)) :pid))
         vec)))

(defn row-key [{:keys [group?]} row] (when row (if group? (:label row) (:pid row))))

;; layout

(defn layout
  "How many lines each part of a frame gets, never more than :height together.
  A small terminal keeps the table and loses the header, then the drawer."
  [{:keys [height detail?]}]
  (let [h (max 1 height)
        footer (if (> h 1) 1 0)
        columns (if (> h 3) 1 0)
        spare (- h footer columns 3)
        header (max 0 (min 5 spare))
        drawer (if detail? (max 0 (min 8 (- spare header))) 0)]
    {:header header :columns columns :drawer drawer :footer footer
     :table (- h header columns drawer footer)}))

(defn- settle
  "Keep the cursor on the row it was on when that row still shows, wherever it
  sorted to; otherwise at the same line. Then scroll it into view."
  [{:keys [sel sel-key scroll] :as st}]
  (let [rs (rows st)
        n (count rs)
        i (or (when sel-key (first (keep-indexed (fn [i r] (when (= sel-key (row-key st r)) i)) rs)))
              (max 0 (min sel (dec n))))
        page (:table (layout st))]
    (assoc st :sel i :sel-key (row-key st (get rs i))
           :scroll (-> scroll (max (- (inc i) page)) (min i) (min (max 0 (- n page))) (max 0)))))

(defn selected [st] (get (rows st) (:sel st)))

;; events

(defn- move [st f]
  (let [n (count (rows st))]
    (assoc st :sel (max 0 (min (dec n) (f (:sel st)))) :sel-key nil)))

(defn- show-detail
  "Load what the open drawer shows when the cursor is on another row than
  before, and again with every sample."
  [before sampled? [st fx]]
  (let [moved? (or (not (:detail? before)) (not= (:sel-key before) (:sel-key st)))]
    (if (and (:detail? st) (or moved? sampled?))
      [(cond-> st moved? (assoc :detail nil)) (cond-> fx (selected st) (conj [:detail (selected st)]))]
      [st fx])))

(defn- regroup
  "The cursor follows the process into its group, and back out to the group's first."
  [st]
  (let [row (selected st)
        st (update st :group? not)]
    (assoc st :sel-key (when row (if (:group? st) (:label row) (:pid row))))))

(defn- normal-key [st k]
  (let [page (max 1 (dec (:table (layout st))))]
    (case k
      (\j :down) [(move st inc) []]
      (\k :up) [(move st dec) []]
      (:pgdn :ctrl-d) [(move st #(+ % page)) []]
      (:pgup :ctrl-u) [(move st #(- % page)) []]
      (\g :home) [(move st (constantly 0)) []]
      (\G :end) [(move st (constantly Long/MAX_VALUE)) []]
      \m [(assoc st :sort :pss) []]
      \c [(assoc st :sort :cpu) []]
      \r [(assoc st :sort :rss) []]
      \p [(assoc st :sort :pid) []]
      \l [(regroup st) []]
      \/ [(assoc st :mode :filter) []]
      (\d :enter) [(if (:detail? st) (assoc st :detail? false :detail nil) (assoc st :detail? true)) []]
      \space [(update st :paused? not) []]
      \R [(assoc st :refreshing? true) [[:refresh]]]
      \K (let [row (selected st)]
           (cond (nil? row) [st []]
                 (:pids row) [(assoc st :status "K stops one process; press l to list them singly") []]
                 :else [st [[:identify row]]]))
      \q [st [[:quit]]]
      :esc (if (:detail? st) [(assoc st :detail? false :detail nil) []] [st [[:quit]]])
      [st []])))

(defn- filter-key [st k]
  (cond
    (= k :enter) [(assoc st :mode :normal) []]
    (= k :esc) [(assoc st :mode :normal :filter "") []]
    (= k :backspace) [(update st :filter #(subs % 0 (max 0 (dec (count %))))) []]
    (= k :ctrl-u) [(assoc st :filter "") []]
    (char? k) [(update st :filter str k) []]
    :else [st []]))

(defn- confirm-key [{:keys [target] :as st} k]
  (let [st (-> st (assoc :mode :normal) (dissoc :target))]
    (if (#{\y \Y} k)
      [st [[:kill target]]]
      [(assoc st :status (str "left " (:label target) " running")) []])))

(defn step
  "[state effects] after EVENT: [:key k], [:data snapshot], [:size [w h]],
  [:detail {:key :value}], [:identified row-with-:start] or [:status text].
  Effects: [:quit] [:refresh] [:detail row] [:identify row] [:kill row]."
  [st [kind x]]
  (let [[after fx]
        (case kind
          :key (let [st (dissoc st :status)]
                 (cond (= x :ctrl-c) [st [[:quit]]]
                       (= :filter (:mode st)) (filter-key st x)
                       (= :confirm (:mode st)) (confirm-key st x)
                       :else (normal-key st x)))
          :data [(if (and (:paused? st) (not (:refreshing? st))) st (-> st (merge x) (dissoc :refreshing?))) []]
          :size [(assoc st :width (first x) :height (second x)) []]
          :detail [(cond-> st (and (:detail? st) (= (:key x) (:sel-key st))) (assoc :detail (:value x))) []]
          :identified [(cond (:start x) (assoc st :mode :confirm :target x)
                             :else (assoc st :status (str (:label x) " (" (:pid x) ") is already gone"))) []]
          :status [(assoc st :status x) []])]
    (show-detail st (= :data kind) [(settle after) fx])))

;; drawing

(defn clean
  "S with every character that might not take exactly one cell as \"?\", so that a
  process name can neither move the cursor nor push the frame out of line."
  [s]
  (str/replace (str s) #"[^\u0020-\u007e\u00a1-\u00ac\u00ae-\u024f\u2010-\u2027\u2190-\u2193\u2500-\u259f]" "?"))

(defn fit
  "SPANS cut to WIDTH cells, with an ellipsis where text was lost."
  [width spans]
  (loop [[[style text :as span] & more] spans, left width, out []]
    (cond
      (or (nil? span) (<= left 0)) out
      (<= (count text) left) (recur more (- left (count text)) (conj out span))
      :else (conj out [style (str (subs text 0 (dec left)) "…")]))))

(def ^:private bars "▁▂▃▄▅▆▇█")

(defn sparkline
  "VALUES as at most WIDTH bars between LO and HI, each the mean of its share."
  [values width lo hi]
  (let [v (vec values) n (count v) w (min n width)]
    (apply str
           (for [i (range w)
                 :let [part (subvec v (quot (* i n) w) (quot (* (inc i) n) w))
                       mean (/ (double (reduce + part)) (count part))
                       share (if (> hi lo) (/ (- mean lo) (double (- hi lo))) 0.0)]]
             (nth bars (max 0 (min 7 (int (* 8 share)))))))))

(defn- autospark [values width]
  (if (seq values) (sparkline values width (min 0 (apply min values)) (apply max values)) ""))

(defn- fmt [pattern & xs] (apply format (cons pattern xs)))
(defn- gib [kb] (/ kb 1048576.0))
(defn- watts [mw] (fmt "%.1f W" (/ mw 1000.0)))
(defn- size [mb] (if (>= mb 1024) (fmt "%.1f G" (/ mb 1024.0)) (str mb " M")))
(defn- compact [n]
  (cond (nil? n) "-" (< n 10000) (str n) (< n 1000000) (str (quot n 1000) "k")
        (< n 10000000) (fmt "%.1fM" (/ n 1e6)) :else (str (quot n 1000000) "M")))

(defn- tone [v warn danger] (cond (nil? v) :text (>= v danger) :danger (>= v warn) :warn :else :ok))

(defn- items
  "One header line: its name, then each [style text] that is known, two spaces apart."
  [name & parts]
  (into [[:label (fmt "%-6s" name)]] (mapcat (fn [part] (when part [part [:text "  "]])) parts)))

(defn- failed [source {:keys [error]}]
  (items source [:dim (if error (clean error) "asking…")]))

(defn- header-lines [{:keys [host sample-error sched ane series]}]
  (let [{:keys [cpu-pct load1 temp-max-c power-mw heatpipe-mw bat-pct bat-status mem-total-kb mem-avail-kb
                zram-orig-kb zram-used-kb psi-some-ms psi-full-ms]} host
        psi #(/ (* 100.0 %) silicon/now-window-ms)
        spark (fn [k hi] (let [vs (map :v (k series))]
                           (when (seq vs) [:accent (sparkline vs 20 0 (or hi (max 1 (apply max vs))))])))]
    [(if host
       (items "CPU"
              (when cpu-pct [(tone cpu-pct 60 90) (fmt "%3.0f %%" (double cpu-pct))])
              (spark :cpu-pct 100)
              (when load1 [:text (fmt "load %.2f" (double load1))])
              (when temp-max-c [(tone temp-max-c 75 90) (fmt "%.0f °C" (double temp-max-c))]))
       (failed "CPU" {:error sample-error}))
     (items "Power"
            (when power-mw [(tone power-mw 12000 25000) (watts power-mw)])
            (spark :power-mw nil)
            (when heatpipe-mw [:text (str "heatpipe " (watts heatpipe-mw))])
            (when bat-pct [(if (and (<= bat-pct 25) (= "Discharging" bat-status)) :warn :text)
                           (str "battery " bat-pct " % " (str/lower-case (clean bat-status)))]))
     (items "RAM"
            (when (and mem-total-kb mem-avail-kb)
              [(tone (/ (double (- mem-total-kb mem-avail-kb)) mem-total-kb) 0.8 0.92)
               (fmt "%.1f of %.1f GiB" (gib (- mem-total-kb mem-avail-kb)) (gib mem-total-kb))])
            (when (and zram-orig-kb zram-used-kb (pos? zram-used-kb))
              [:text (fmt "zram %.1f in %.1f GiB, %.1f×" (gib zram-orig-kb) (gib zram-used-kb) (/ (double zram-orig-kb) zram-used-kb))])
            (when psi-some-ms
              [(tone (psi (or psi-full-ms 0)) 2.0 10.0)
               (fmt "PSI some %.1f %% full %.1f %%" (psi psi-some-ms) (psi (or psi-full-ms 0)))]))
     (if (:state sched)
       (let [{:keys [regime slice-us p-spill? dispatches p-spills pinned?]} sched]
         (items "Sched"
                [(if (= "enabled" (:state sched)) :ok :warn) (clean (or regime (:state sched)))]
                (when pinned? [:warn "pinned"])
                (when (some? p-spill?) [:text (str "P-spill " (if p-spill? "on" "off") (when p-spills (str " (" (compact p-spills) ")")))])
                (when slice-us [:text (fmt "slice %.1f ms" (/ slice-us 1000.0))])
                [:dim (str "dispatches " (str/join " " (for [[lane k] [["rt" :rt] ["comp" :compositor] ["focus" :focused] ["normal" :normal] ["batch" :batch-bg]]]
                                                         (str lane " " (compact (k dispatches))))))]))
       (failed "Sched" sched))
     (if (:models ane)
       (let [{:keys [models pinned-mib cap-mib governor]} ane]
         (items "ANE"
                (if (seq models)
                  [:ok (str (str/join ", " (map (comp clean :key) models)) ", " pinned-mib (when cap-mib (str " of " cap-mib)) " MiB")]
                  [:text "no model resident"])
                (when governor [(if (:paused? governor) :warn :text) (if (:paused? governor) "background paused" "governor open")])
                (when governor [:dim (fmt "PSI %.2f %% heatpipe %.1f W" (:psi-some governor) (:heatpipe-w governor))])))
       (failed "ANE" ane))]))

(defn- columns [w cells-of]
  (let [label-w (max 8 (- w 37))]
    (fn [row] (let [[pid label pss rss cpu] (cells-of row)]
                (fmt (str "%8s  %-" label-w "s %8s %8s %7s") pid
                     (if (> (count label) label-w) (str (subs label 0 (dec label-w)) "…") label) pss rss cpu)))))

(defn- row-cells [{:keys [pid pids label pss-mb rss-mb cpu-ms]}]
  [(if pids (str "×" (count pids)) (str pid)) (clean label) (size (or pss-mb 0)) (size (or rss-mb 0))
   (fmt "%.0f %%" (/ (* 100.0 (or cpu-ms 0)) silicon/now-window-ms))])

(defn- column-line [{:keys [sort group? width]}]
  (let [mark (fn [k s] (if (= k sort) (str s (if (= k :pid) "↑" "↓")) s))]
    [[:heading ((columns width identity) [(if group? "PROCS" (mark :pid "PID")) (if group? "LABEL (grouped)" "PROCESS")
                                          (mark :pss "PSS") (mark :rss "RSS") (mark :cpu "CPU")])]]))

(defn- table-lines [{:keys [scroll sel width] :as st} n]
  (let [draw (columns width row-cells)
        rs (rows st)]
    (if (and (empty? rs) (pos? n))
      [[[:dim (cond (seq (:filter st)) "no process matches the filter"
                    (:sample-error st) (clean (:sample-error st))
                    :else "sampling…")]]]
      (vec (map-indexed (fn [i row]
                          (let [text (draw row)]
                            (if (= sel (+ scroll i))
                              [[:selected (str text (apply str (repeat (- width (count text)) " ")))]]
                              [[:text text]])))
                        (take n (drop scroll rs)))))))

(defn- history-line [name points show width]
  (if (seq points)
    (let [vs (map :v points)]
      [[:label name] [:accent (autospark vs (max 8 (min 60 (- width 50))))]
       [:text (str "  now " (show (last vs)) "  peak " (show (apply max vs)))]])
    [[:label name] [:dim "no samples in the last hour"]]))

(defn- drawer-lines [{:keys [detail width] :as st}]
  (let [{:keys [pid pids label]} (selected st)
        {:keys [proc history gone?]} detail
        mb #(size (quot (or % 0) 1024))]
    (into [[[:heading (str "── " (clean label) " " (if pids (str "(" (count pids) " processes) ") (str "(" pid ") "))
                           (apply str (repeat width "─")))]]]
          (cond
            (nil? detail) [[[:dim "reading…"]]]
            :else
            (concat
             (cond
               pids [[[:label "pids      "] [:text (str/join " " pids)]]]
               gone? [[[:warn "it has exited"]]]
               :else
               [[[:label "command   "] [:text (clean (:cmdline proc))]]
                [[:label "state     "] [:text (str (clean (:state proc)) ", " (:threads proc) " threads, parent " (:ppid proc))]]
                [[:label "memory    "] [:text (str "RSS " (mb (:rss-kb proc)) ", peak " (mb (:peak-rss-kb proc))
                                                   ", swapped " (mb (:swap-kb proc)) ", OOM score " (or (:oom-score proc) "-"))]]
                [[:label "cgroup    "] [:text (clean (:cgroup proc))]]])
             [(history-line "PSS 1 h   " (:pss-kb history) mb width)
              (history-line "CPU 1 h   " (:cpu-ms history) #(fmt "%.1f s" (/ % 1000.0)) width)]
             [[[:dim "The history is per label: it adds up all processes of that name."]]])))))

(def ^:private help "j/k move  m/c/r/p sort  l group  / filter  d details  K stop  Space pause  R refresh  q quit")

(defn- footer-line [{:keys [mode target status paused?] needle :filter}]
  (case mode
    :confirm [[:danger (str "Stop " (clean (:label target)) " (" (:pid target) ")? y/N")]]
    :filter [[:label "/"] [:text (str (clean needle) "█")] [:dim "  Enter keeps it, Esc clears it"]]
    (cond-> []
      paused? (conj [:warn "paused  "])
      (seq needle) (conj [:label (str "/" (clean needle) "  ")])
      :always (conj (if status [:warn (clean status)] [:dim help])))))

(defn frame
  "ST as exactly :height lines of spans, none wider than :width."
  [{:keys [width height] :as st}]
  (let [{:keys [header drawer table footer] cols :columns} (layout st)
        w (max 1 width)
        st (assoc st :width w)
        pad (fn [n lines] (vec (take n (concat lines (repeat [])))))]
    (mapv #(fit w %)
          (take (max 1 height)
                (concat (pad header (when (pos? header) (header-lines st)))
                        (pad cols [(column-line st)])
                        (pad table (table-lines st table))
                        (pad drawer (when (pos? drawer) (drawer-lines st)))
                        (pad footer [(footer-line st)]))))))

(def ^:private codes
  {:label "1;36" :dim "2" :ok "32" :warn "33" :danger "1;31" :accent "35" :heading "1" :selected "7"})

(defn line-text [spans] (apply str (map second spans)))

(defn- line-ansi [spans]
  (apply str (for [[style text] spans]
               (if-let [c (codes style)] (str "\u001b[" c "m" text "\u001b[0m") text))))

;; keys

(def ^:private escapes
  {"[A" :up "[B" :down "[H" :home "[F" :end "[1~" :home "[4~" :end "[5~" :pgup "[6~" :pgdn
   "OA" :up "OB" :down "OH" :home "OF" :end})

(defn- read-escape
  "The key of an escape sequence, after its ESC: up to the final byte, so that
  an unknown sequence is one ignored key and not its letters typed one by one."
  [next-byte]
  (let [a (next-byte)]
    (cond
      (neg? a) :esc
      (#{\[ \O} (char a))
      (loop [s (str (char a))]
        (let [b (next-byte)]
          (cond (neg? b) :unknown
                (<= 0x40 b 0x7e) (get escapes (str s (char b)) :unknown)
                (> (count s) 32) :unknown
                :else (recur (str s (char b))))))
      :else :unknown)))

(defn read-key
  "The next key from NEXT-BYTE, which answers -1 when no byte is waiting; nil then."
  [next-byte]
  (let [b (next-byte)]
    (case (long b)
      -1 nil
      27 (read-escape next-byte)
      (10 13) :enter
      (8 127) :backspace
      3 :ctrl-c
      4 :ctrl-d
      21 :ctrl-u
      (if (<= 32 b 126) (char b) :unknown))))

;; the live edge

(def ^:private hour-ms 3600000)

(defn snapshot
  "Everything a frame shows, each source asked at once."
  []
  (let [sched (future (silicon/sched))
        ane (future (silicon/ane))
        series (future (let [since (- (System/currentTimeMillis) hour-ms)]
                         {:cpu-pct (facts/series :obs/cpu-pct since) :power-mw (facts/series :obs/power-mw since)}))
        {:keys [host procs error]} (silicon/sample)]
    {:host host :procs (or procs []) :sample-error error :sched @sched :ane @ane :series @series}))

(defn- detail [{:keys [pid pids label]}]
  (let [proc (when-not pids (silicon/proc-detail pid))]
    {:proc proc :gone? (and (nil? pids) (nil? proc))
     :history (facts/proc-history label (- (System/currentTimeMillis) hour-ms))}))

(defn- stty! [& args]
  (p/sh ["sh" "-c" (str "stty " (str/join " " args) " </dev/tty")]))

(defn- tty-size []
  (let [[h w] (map parse-long (re-seq #"\d+" (str (:out (stty! "size" "2>/dev/null")))))
        from-env #(some-> (System/getenv %) parse-long)]
    (if (and h w (pos? h) (pos? w)) [w h] [(or (from-env "COLUMNS") 100) (or (from-env "LINES") 32)])))

(defn- draw! [lines]
  ;; Erase each line before writing it: after a full line the cursor waits on
  ;; the last column, and erasing from there would take its last character.
  (print (str "\u001b[H" (str/join "\r\n" (map #(str "\u001b[K" (line-ansi %)) lines))))
  (flush))

(defn- effect!
  "Run one effect and give the event it answers with, or nil."
  [st [kind row]]
  (case kind
    :detail [:detail {:key (row-key st row) :value (detail row)}]
    :identify [:identified (assoc row :start (silicon/start-of (:pid row)))]
    :kill [:status (silicon/terminate! row)]
    nil))

(defn- handle
  "ST after EVENT and the events its effects answer with, and whether to quit."
  [st event]
  (loop [st st, events [event], quit? false]
    (if-let [[e & more] (seq events)]
      (let [[st fx] (step st e)]
        (recur st (into (vec more) (keep #(effect! st %)) fx) (or quit? (boolean (some #{[:quit]} fx)))))
      [st quit?])))

(defn- key-bytes
  "A function giving the next byte typed, or -1 when none comes within 200 ms.
  Its own thread reads, because a read of System/in waits until a byte comes,
  whatever the terminal's VTIME says. The end of input reads as Ctrl-C."
  []
  (let [in System/in
        typed (LinkedBlockingQueue.)]
    (doto (Thread. (fn [] (loop []
                            (let [b (.read in)]
                              (.put typed (if (neg? b) 3 b))
                              (when-not (neg? b) (recur))))))
      (.setDaemon true)
      (.start))
    #(or (.poll typed 200 TimeUnit/MILLISECONDS) -1)))

(defn- interact! []
  (let [next-byte (key-bytes)]
    (loop [st (first (step initial [:size (tty-size)])), job (future (snapshot)), due 0, drawn nil]
      (let [lines (frame st)]
        (when (not= lines drawn) (draw! lines))
        (let [k (read-key next-byte)
              [st quit?] (if k (handle st [:key k]) [st false])
              now (System/currentTimeMillis)]
          (cond
            quit? nil
            (and job (realized? job))
            (let [size (tty-size)
                  [st] (handle st [:size size])
                  [st] (handle st [:data @job])]
              (recur st nil (+ now refresh-ms) (when (= size [(:width st) (:height st)]) lines)))
            (and (nil? job) (or (:refreshing? st) (and (not (:paused? st)) (>= now due))))
            (recur st (future (snapshot)) due lines)
            (and (nil? job) (>= now due))
            (recur (first (handle st [:size (tty-size)])) nil (+ now refresh-ms) lines)
            :else (recur st job due lines)))))))

(defn run!
  "The interactive screen. The terminal is put back however it ends; a signal
  skips `finally`, so a shutdown hook puts it back too."
  []
  (let [{:keys [exit out]} (stty! "-g")
        saved (str/trim (str out))]
    (if-not (and (zero? exit) (seq saved))
      (do (binding [*out* *err*] (println "obs top: needs a terminal; use obs top --once")) 2)
      (let [restore (delay (print "\u001b[?25h\u001b[?1049l") (flush) (stty! saved))]
        (.addShutdownHook (Runtime/getRuntime) (Thread. (fn [] @restore)))
        (try
          (stty! "raw" "-echo")
          (print "\u001b[?1049h\u001b[?25l")
          (interact!)
          0
          (finally @restore))))))

(defn once!
  "Print one frame. OPTS: :plain without colours, :width and :height, else the terminal's."
  [{:keys [plain width height]}]
  (let [n (fn [k v default] (if v (or (some-> (str v) parse-long (#(when (pos? %) %)))
                                      (throw (ex-info (str "--" k " takes a positive number") {})))
                                default))
        [w h] (tty-size)
        [st] (step initial [:size [(n "width" width w) (n "height" height h)]])
        [st] (step st [:data (snapshot)])]
    (doseq [l (frame st)] (println ((if plain line-text line-ansi) l)))
    0))
