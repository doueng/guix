#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[babashka.process :as p]
         '[cheshire.core :as json] '[clojure.string :as str] '[snabb.pty :as pty]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen] '[clojure.test.check.properties :as prop])
(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[obs.facts :as facts] '[obs.silicon :as silicon] '[obs.top :as top])

(def failures (atom 0))
(defn check [name ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") name (when (and detail (not ok)) (str " - " (pr-str detail))))))

(def seed (or (some-> (System/getenv "TOP_SEED") parse-long) (System/currentTimeMillis)))
(def reached (atom {}))
(defn reach! [suite & labels] (swap! reached update suite (fnil into #{}) (remove nil? labels)))

(defn property
  "Run PROP N times, then require that its cases reached every one of WANTED."
  [name n prop wanted]
  (let [r (tc/quick-check n prop :seed seed :max-size 60)]
    (check (str name " (TOP_SEED=" seed ")") (true? (:pass? r))
           (or (get-in r [:shrunk :smallest]) (:fail r)))
    (let [missing (remove (get @reached name #{}) wanted)]
      (check (str name ": the cases reach " (count wanted) " situations") (empty? missing) missing))))

;; processes

(def labels ["agy" "claude-code" "chrome renderer" "Chrome GPU" "" "12" "日本語 process" "a\u001b[2Jb" "e\u0301e\u0301" "😀 app"
             (apply str (repeat 300 "long"))])
(def gen-proc
  (gen/let [label (gen/frequency [[5 (gen/elements labels)] [1 gen/string]])
            pss (gen/elements [0 1 99 1023 1024 1025 16000]) rss (gen/choose 0 16000) cpu (gen/elements [0 10 990 8000])]
    {:label label :pss-mb pss :rss-mb rss :cpu-ms cpu}))
(def gen-procs
  (gen/let [n (gen/frequency [[1 (gen/return 0)] [2 (gen/choose 1 3)] [4 (gen/choose 4 60)]])
            procs (gen/vector gen-proc n)
            pids (gen/vector-distinct (gen/choose 1 200) {:num-elements n :max-tries 1000})]
    (mapv #(assoc %1 :pid %2) procs pids)))
(def gen-filter (gen/frequency [[3 (gen/return "")] [3 (gen/elements ["a" "CHROME" "1" "renderer" "zzz" "." "["])] [1 gen/string-ascii]]))

(defn wanted?
  "The filter's promise, told without the code: the needle is somewhere in the
  label or the pid, whatever the case."
  [needle {:keys [label pid]}]
  (boolean (some #(re-find (re-pattern (str "(?i)" (java.util.regex.Pattern/quote needle))) %) [(str label) (str pid)])))

(property "grouping conserves the filtered processes and their figures" 300
  (prop/for-all [procs gen-procs needle gen-filter by (gen/elements [:pss :cpu :rss :pid])]
    (let [kept (filter #(wanted? needle %) procs)
          rs (top/rows (assoc top/initial :procs procs :filter needle :group? true :sort by))
          total (fn [k xs] (reduce + (map k xs)))]
      (reach! "grouping conserves the filtered processes and their figures"
              (when (some #(> (count (:pids %)) 1) rs) :shared-label) (when (empty? procs) :no-processes)
              (when (and (seq procs) (empty? kept)) :filter-drops-all) (when (< 0 (count kept) (count procs)) :filter-drops-some))
      (and (= (sort (map :pid kept)) (sort (mapcat :pids rs)))
           (= (count rs) (count (set (map :label rs))) (count (set (map :label kept))))
           (every? #(= (total % kept) (total % rs)) [:pss-mb :rss-mb :cpu-ms]))))
  [:shared-label :no-processes :filter-drops-all :filter-drops-some])

(property "sorting loses no process and orders neighbours" 300
  (prop/for-all [procs gen-procs [by k] (gen/elements [[:pss :pss-mb] [:cpu :cpu-ms] [:rss :rss-mb] [:pid :pid]])]
    (let [rs (top/rows (assoc top/initial :procs procs :sort by))
          pairs (partition 2 1 rs)]
      (reach! "sorting loses no process and orders neighbours" by (when (some (fn [[a b]] (= (k a) (k b))) pairs) :tie))
      (and (= (set procs) (set rs)) (= (count procs) (count rs))
           (every? (fn [[a b]] (if (= :pid by) (< (:pid a) (:pid b))
                                   (or (> (k a) (k b)) (and (= (k a) (k b)) (< (:pid a) (:pid b)))))) pairs))))
  [:pss :cpu :rss :pid :tie])

;; sessions

(def gen-key
  {:move (gen/elements [\j \k :up :down :pgdn :pgup \g \G :home :end])
   :sort (gen/elements [\m \c \r \p])
   :group (gen/return \l)
   :filter (gen/elements [\/ \a \1 :backspace :enter :esc :ctrl-u])
   :detail (gen/elements [\d :enter])
   :stop (gen/elements [\K \K \y \Y \n])
   :pause (gen/elements [\space \R])
   :junk (gen/elements [:unknown \z \?])})

(def gen-host
  (gen/let [host (gen/hash-map :cpu-pct (gen/choose 0 100) :load1 (gen/choose 0 500) :temp-max-c (gen/choose 0 110) :power-mw (gen/choose 0 60000)
                               :heatpipe-mw (gen/choose 0 60000) :bat-pct (gen/choose 0 100) :bat-status (gen/elements ["Charging" "\u001b[H"])
                               :mem-total-kb (gen/return 16000000) :mem-avail-kb (gen/choose 0 16000000) :zram-orig-kb (gen/choose 0 9000000)
                               :zram-used-kb (gen/elements [0 1 2000000]) :psi-some-ms (gen/choose 0 1000) :psi-full-ms (gen/choose 0 1000))
            absent (gen/set (gen/elements (vec (keys {:cpu-pct 1 :power-mw 1 :mem-avail-kb 1 :zram-orig-kb 1 :psi-full-ms 1 :bat-status 1 :temp-max-c 1}))))]
    (apply dissoc host absent)))

(def gen-data
  (gen/let [procs gen-procs host (gen/frequency [[5 gen-host] [1 (gen/return nil)]])
            power (gen/vector (gen/choose 0 60000) 0 50)
            sched (gen/elements [{:error "no scheduler\u0007"} {:state "disabled"}
                                 {:state "enabled" :regime "warm" :slice-us 3000 :p-spill? true :p-spills 12345678 :pinned? true
                                  :dispatches {:rt 1 :compositor 20000 :focused 3000000 :normal 400000000 :batch-bg nil}}])
            ane (gen/elements [{:error "no ane-d"} {:models [] :pinned-mib 0}
                               {:models [{:key "模型"} {:key "b"}] :pinned-mib 10 :cap-mib 20
                                :governor {:psi-some 0.1 :heatpipe-w 9.0 :paused? true}}])]
    [:data {:procs procs :host host :sample-error (when-not host "no sampler") :sched sched :ane ane
            :series {:power-mw (map-indexed (fn [i v] {:t i :v v}) power)}}]))

(def gen-events
  (gen/let [active (gen/not-empty (gen/set (gen/elements (vec (keys gen-key)))))
            weights (gen/vector (gen/choose 1 10) (count active))
            data-weight (gen/choose 1 6)
            start gen-data
            n (gen/frequency [[3 (gen/choose 0 8)] [2 (gen/choose 9 60)] [1 (gen/choose 61 200)]])
            events (gen/vector
                    (gen/frequency (into [[data-weight gen-data]
                                          [1 (gen/fmap (fn [wh] [:size wh])
                                                       (gen/tuple (gen/elements [1 2 7 40 80 200]) (gen/elements [1 2 3 4 5 9 12 24 60])))]]
                                         (map (fn [w a] [w (gen/fmap (fn [k] [:key k]) (gen-key a))]) weights active)))
                    n)]
    (into [start] events)))

(defn one-cell?
  "Whether a terminal gives C one cell: no control, combining, East Asian wide or surrogate character."
  [c]
  (let [n (int c)]
    (not (or (< n 0x20) (<= 0x7f n 0x9f) (= n 0xad) (<= 0x300 n 0x36f) (<= 0x1100 n 0x115f) (<= 0x200b n 0x200f)
             (<= 0x202a n 0x202e) (<= 0x2e80 n 0xffff) (> n 0xffff)))))

(defn answers
  "The events the live edge would give for EFFECTS. Every third pid is gone."
  [st effects]
  (keep (fn [[kind row]]
          (case kind
            :identify [:identified (assoc row :start (when (pos? (mod (:pid row) 3)) (* 7 (:pid row))))]
            :detail [:detail {:key (top/row-key st row) :value (if (:pids row) {:history nil} {:proc {:cmdline "x\u0000y" :rss-kb 5} :history {:pss-kb [{:t 1 :v 5}]}})}]
            :kill [:status "sent"]
            nil))
        effects))

(defn frame-ok? [{:keys [width height] :as st}]
  (let [lines (map top/line-text (top/frame st))
        shown (filter #(some (fn [[style]] (= :selected style)) %) (top/frame st))]
    (and (= height (count lines))
         (every? #(<= (count %) width) lines)
         (every? #(every? one-cell? %) lines)
         (= (count shown) (if (seq (top/rows st)) 1 0)))))

(defn transition-problem
  "What STEP from A to B on EVENT broke, or nil."
  [a [kind x :as event] b fx]
  (let [present (fn [st] (set (map #(top/row-key st %) (top/rows st))))
        kills (filter #(= :kill (first %)) fx)]
    (cond
      (not (if (seq (top/rows b)) (contains? (present b) (:sel-key b)) (nil? (:sel-key b)))) :cursor-off-the-table
      (and (= :data kind) (contains? (present b) (:sel-key a)) (not= (:sel-key a) (:sel-key b))) :cursor-lost-its-process
      (and (= :data kind) (:paused? a) (not (:refreshing? a)) (not= (:procs a) (:procs b))) :moved-while-paused
      (and (seq kills) (not (and (= :confirm (:mode a)) (#{[:key \y] [:key \Y]} event)))) :killed-unasked
      (and (seq kills) (not= kills [[:kill (:target a)]])) :killed-another
      (and (= :confirm (:mode b)) (not= :confirm (:mode a)) (not= :identified kind)) :asked-before-identifying
      (and (= :confirm (:mode a)) (= :key kind) (= :confirm (:mode b))) :question-stuck
      (and (= [:key \q] event) (not= :filter (:mode a)) (not= :confirm (:mode a)) (not (some #{[:quit]} fx))) :will-not-quit)))

(property "a session: cursor, pause, stop and frame hold after every event" 250
  (prop/for-all [events gen-events]
    (let [name "a session: cursor, pause, stop and frame hold after every event"]
      (loop [st top/initial, asked nil, queue events]
        (if-let [[e & more] (seq queue)]
          (let [[b fx] (top/step st e)
                identify (some #(when (= :identify (first %)) (second %)) fx)
                problem (transition-problem st e b fx)
                kill (some #(when (= :kill (first %)) (second %)) fx)]
            (reach! name (when kill :killed) (when (and (= :confirm (:mode st)) (= :normal (:mode b)) (not kill)) :declined)
                    (when (and (= :data (first e)) (= :confirm (:mode st))) :data-under-a-question)
                    (when (and (= :data (first e)) (:paused? st)) :data-while-paused)
                    (when (and (= :data (first e)) (:sel-key st) (= (:sel-key st) (:sel-key b)) (not= (:sel st) (:sel b))) :cursor-followed)
                    (when (pos? (:scroll b)) :scrolled) (when (and (:detail? b) (:detail b)) :drawer)
                    (when (< (:height b) 4) :tiny) (when (and (= :identified (first e)) (nil? (:start (second e)))) :gone-before-asking))
            (cond
              problem (throw (ex-info (str problem) {:event e}))
              (and kill (not= (:pid kill) (:pid asked))) (throw (ex-info "killed a process K was not pressed on" {}))
              (not (frame-ok? b)) (throw (ex-info "bad frame" {:size [(:width b) (:height b)]}))
              :else (recur b (or identify asked) (concat (answers b fx) more))))
          true))))
  [:killed :declined :data-under-a-question :data-while-paused :cursor-followed :scrolled :drawer :tiny :gone-before-asking])

;; keys

(def key-bytes
  {:up ["\u001b[A" "\u001bOA"] :down ["\u001b[B" "\u001bOB"] :pgup ["\u001b[5~"] :pgdn ["\u001b[6~"] :home ["\u001b[H" "\u001b[1~"]
   :end ["\u001b[F" "\u001b[4~"] :enter ["\r" "\n"] :backspace ["\u007f" "\b"] :ctrl-c ["\u0003"]
   :unknown ["\u001b[1;5C" "\u001b[200~" "\u001bx"] \j ["j"] \K ["K"] \/ ["/"] \space [" "] \~ ["~"]})
(def gen-typed (gen/let [k (gen/elements (vec (keys key-bytes))) s (gen/elements (key-bytes k))] [k s]))
(property "keys typed in one burst come back one by one" 300
  (prop/for-all [typed (gen/vector gen-typed 0 40) esc? gen/boolean]
    (let [left (atom (concat (mapcat (fn [[_ s]] (map int s)) typed) (when esc? [27])))
          next-byte (fn [] (let [[b & more] @left] (reset! left more) (or b -1)))]
      (reach! "keys typed in one burst come back one by one" (when esc? :bare-escape) (when (> (count typed) 20) :long-burst))
      (= (concat (map first typed) (when esc? [:esc])) (take-while some? (repeatedly #(top/read-key next-byte))))))
  [:bare-escape :long-burst])

;; facts

(defn store
  "A query function over DATOMS ([e a v ms]): the fact store's answers to the
  one-clause queries obs.facts asks, worked out by scanning."
  [datoms]
  (fn [{:keys [find since] [clause] :where}]
    (let [slot (fn [s] (keyword (subs (name s) 1)))
          bound (for [[e a v ms] datoms
                      :let [fact [e a v (* 1000000 ms)]]
                      :when (and (>= (peek fact) since)
                                 (every? (fn [[pattern x]] (or (symbol? pattern) (= pattern x))) (map vector clause fact)))]
                  (into {} (keep (fn [[pattern x]] (when (and (symbol? pattern) (not= '_ pattern)) [(slot pattern) x]))) (map vector clause fact)))]
      (if (seq? (last find))
        (map (fn [[k bs]] (assoc k :count-t (count bs))) (group-by #(select-keys % (map slot (butlast find))) bound))
        (map #(select-keys % (map slot find)) bound)))))

(def now 1800000000000)
(def gen-samples
  "Sampling times before now, 5 s or a minute apart, the processes each saw and its host figures."
  (gen/let [gaps (gen/vector (gen/elements [5000 60000 60000 900000]) 0 12)
            age (gen/elements [0 4000 59000 599000 601000])
            samples (gen/vector (gen/tuple (gen/vector (gen/tuple (gen/elements ["agy" "chrome" "zig"]) (gen/choose 0 900000) (gen/choose 0 2)) 0 5)
                                           (gen/choose 0 16000000) (gen/elements [nil 100 20000]))
                                (count gaps))]
    (mapv (fn [at [procs avail power]] {:at at :procs procs :avail avail :power power})
          (reverse (reductions - (- now age) gaps)) samples)))
(defn datoms-of [samples]
  (mapcat (fn [{:keys [at procs avail power]}]
            (concat [[1 :obs/mem-avail-kb avail at]] (when power [[1 :obs/power-mw power at]])
                    (mapcat (fn [i [label pss nth-entity]]
                              (let [e [label nth-entity]]
                                [[e :proc/label label (+ at i)] [e :proc/pss-kb pss (+ at i)] [e :proc/cpu-ms (inc i) (+ at i)]]))
                            (range) procs)))
          samples))
(def gen-facts
  "Samples and their datoms in the order the store happens to answer: any."
  (gen/let [samples gen-samples
            order (gen/vector (gen/choose 0 1000000) (count (datoms-of samples)))]
    {:samples samples :datoms (mapv second (sort-by first (map vector order (datoms-of samples))))}))
(property "facts: the latest sample and a label's history are what was sampled" 300
  (prop/for-all [{:keys [samples datoms]} gen-facts]
    (let [name "facts: the latest sample and a label's history are what was sampled"
          q (store datoms)
          recent (filter #(>= (:at %) (- now facts/latest-ms)) samples)
          with-procs (last (filter (comp seq :procs) recent))
          hour (- now 3600000)
          sum (fn [ps] (reduce + (map second ps)))]
      (reach! name (when (empty? recent) :too-old) (when (and (last recent) (nil? (:power (last recent))) (some :power recent)) :attribute-missing)
              (when (some #(> (count (filter (comp #{"agy"} first) (:procs %))) 1) samples) :label-shared)
              (when (some (fn [{:keys [procs]}] (< 1 (count (set (keep (fn [[l _ e]] (when (= l "agy") e)) procs))))) samples) :entities-share-a-label)
              (when (and with-procs (not= with-procs (last recent))) :last-sample-without-processes))
      (and (= (some-> (last recent) (select-keys [:at :avail :power]) (update-vals identity) (#(into {} (remove (comp nil? val)) %)))
              (some-> (facts/host-latest now q) (dissoc :psi-window-ms) (clojure.set/rename-keys {:mem-avail-kb :avail :power-mw :power})))
           (= (update-vals (group-by first (:procs with-procs)) sum)
              (into {} (map (juxt :label :pss-kb)) (facts/procs-latest now q)))
           (= (for [{:keys [at procs]} samples :let [mine (filter (comp #{"agy"} first) procs)] :when (and (seq mine) (>= at hour))] (sum mine))
              (map :v (:pss-kb (facts/proc-history "agy" hour q)))))))
  [:too-old :attribute-missing :label-shared :entities-share-a-label :last-sample-without-processes])

;; parsers

(def ane-text
  (str "resident: 9 matrices, 2 slot(s), 210 MiB / 512 MiB cap\n"
       "  slot 1: key=\"moonshine mini\" prio=P2 mode=resident mats=7 group=1 anep=7 refs=1 idle=3s pinned=200 MiB\n"
       "  slot 2: key=\"kws\" prio=P0 mode=wired mats=2 group=1 anep=2 refs=0 idle=60s pinned=10 MiB\n"
       "governor: MemAvail=3464 MiB PSI(some=0.35% full=0.10%) heatpipe=13.7W batt=86% (discharging) p3_paused=1 abi=1.1\n"))
(doseq [[what want got]
        [["ane-d: resident models and the governor"
          {:models [{:key "moonshine mini" :mode "resident" :mats 7 :idle-s 3 :pinned-mib 200} {:key "kws" :mode "wired" :mats 2 :idle-s 60 :pinned-mib 10}]
           :pinned-mib 210 :cap-mib 512 :governor {:mem-avail-mib 3464 :psi-some 0.35 :psi-full 0.1 :heatpipe-w 13.7 :paused? true}}
          (silicon/parse-ane ane-text)]
         ["ane-d: nothing resident" {:models [] :pinned-mib 0} (silicon/parse-ane "no model resident\n")]
         ["ane-d: anything else is an error" {:error "segfault"} (silicon/parse-ane "\nsegfault\n")]
         ["schedctl: its state map"
          {:state "enabled" :regime "hot-stress" :slice-us 2000 :p-spill? false :pinned? false :p-spills 4 :dispatches {:rt 1}}
          (silicon/parse-sched "{:state \"enabled\" :policy {:regime :hot-stress :batch-slice-us 2000 :allow-p-spill? false :pinned? false} :stats {:dispatches {:rt 1} :p-spills 4}}")]
         ["schedctl: not a map is an error" {:error "j313-sched is not loaded"} (silicon/parse-sched "j313-sched is not loaded")]
         ["obs-sampler: truncated JSON is an error" [:error] (keys (silicon/parse-sample "{\"host\":{"))]
         ["stat: the start time counts from the comm's last ')'" 500
          (silicon/parse-start "10 (a) b) c) S 1 0 0 0 0 0 0 0 0 0 300 0 0 0 0 0 0 0 500 0")]
         ["stat: a gone process has none" nil (silicon/parse-start nil)]]]
  (check what (= want got) got))

;; the real script

(def tmp (str (fs/create-temp-dir {:prefix "obs-top-test"})))
(defn put! [rel s] (let [f (str tmp "/" rel)] (fs/create-dirs (fs/parent f)) (spit f s) f))
(defn stub! [name out] (let [f (put! name (str "#!/bin/sh\ncat <<'EOF'\n" out "\nEOF\n"))] (fs/set-posix-file-permissions f "rwx------") f))
(def victim (p/process ["sleep" "600"] {:out :string :err :string}))
(def victim-pid (.pid ^java.lang.Process (:proc victim)))
(put! (str "proc/" victim-pid "/status") "Name:\tvictim\nState:\tS (sleeping)\nPPid:\t1\nThreads:\t3\nVmHWM:\t 4096 kB\nVmRSS:\t 2048 kB\nVmSwap:\t 1024 kB\n")
(put! (str "proc/" victim-pid "/cmdline") "victim\u0000--flag\u0000")
(put! (str "proc/" victim-pid "/cgroup") "0::/c2\n")
(put! (str "proc/" victim-pid "/oom_score") "666\n")
(put! (str "proc/" victim-pid "/stat") (str victim-pid " (victim) S 1 0 0 0 0 0 0 0 0 0 1 0 0 0 0 0 0 0 77 0"))
(def env
  {"OBS_SAMPLER" (stub! "sampler" (json/generate-string
                                   {:host {:cpu-pct 42.0 :load1 1.5 :temp-max-c 50.0 :power-mw 9000 :heatpipe-mw 7000 :bat-pct 80 :bat-status "Discharging"
                                           :mem-total-kb 16000000 :mem-avail-kb 8000000 :zram-orig-kb 4000000 :zram-used-kb 1000000 :psi-some-ms 10 :psi-full-ms 0}
                                    :procs [{:pid victim-pid :label "victim" :rss-mb 300 :pss-mb 200 :cpu-ms 250}
                                            {:pid 1 :label "other" :rss-mb 100 :pss-mb 100 :cpu-ms 0}]}))
   "OBS_J313_CTL" (stub! "schedctl" "{:state \"enabled\" :policy {:regime :warm :batch-slice-us 3000 :allow-p-spill? true} :stats {:dispatches {:rt 5}}}")
   "OBS_ANE_CTL" (stub! "ane" (str/trim ane-text))
   "OBS_PROC" (str tmp "/proc") "VIRKE_FACTS_DIR" (str tmp "/facts") "VIRKE_FACTS_RUNTIME_DIR" (str tmp "/facts")})
(fs/create-dirs (str tmp "/facts"))
(def obs (str root "/desktop/bin/obs"))

(let [{:keys [exit out err]} (p/sh [obs "top" "--once" "--plain" "--width" "90" "--height" "12"] {:extra-env env})
      lines (str/split-lines out)]
  (check "obs top --once prints one plain frame of the asked size"
         (and (zero? exit) (<= (count lines) 12) (every? #(<= (count %) 90) lines) (not (str/includes? out "\u001b"))) [exit err out])
  (check "it shows every source" (every? #(str/includes? out %) ["42 %" "9.0 W" "4.0×" "warm" "moonshine mini, kws" "victim" "200 M"]) out))
(let [{:keys [exit err]} (p/sh [obs "top" "--once" "--width" "wide"] {:extra-env env})]
  (check "a width that is no number is refused" (and (= 2 exit) (str/includes? err "--width")) [exit err]))
(let [{:keys [exit out]} (p/sh [obs "top" "--once" "--plain" "--width" "90" "--height" "12"]
                              {:extra-env (merge env (zipmap ["OBS_SAMPLER" "OBS_J313_CTL" "OBS_ANE_CTL"] (repeat (str tmp "/missing"))))})]
  (check "missing daemons cost their own lines, not the frame" (and (zero? exit) (str/includes? out "PROCESS")) [exit out]))

(defn read-until
  "What PTY prints up to the first output in which PRED holds, or nil at its end or after 30 s without any."
  [t pred]
  (loop [seen ""]
    (let [b (pty/read t {:timeout-ms 30000})
          seen (str seen (when b (String. ^bytes b "UTF-8")))]
      (cond (pred seen) seen (or (nil? b) (zero? (count b))) nil :else (recur seen)))))
(defn shows? [& xs] (fn [s] (every? #(str/includes? s %) xs)))
(def restored "\u001b[?25h\u001b[?1049l")

(let [t (pty/spawn ["sh" "-c" (str "stty -g; " obs " top; stty -g")] {:rows 24 :cols 100 :extra-env env})
      before (read-until t (shows? "victim"))]
  (check "on a terminal it samples and draws" before)
  (pty/write t "d")
  (check "the drawer shows /proc's account" (read-until t (shows? "victim --flag" "3 threads" "OOM score 666" "/c2")))
  (pty/write t "K")
  (check "K asks first" (read-until t (shows? (str "Stop victim (" victim-pid ")? y/N"))))
  (pty/write t "n")
  (check "n leaves it running" (and (read-until t (shows? "left victim running")) (.isAlive ^java.lang.Process (:proc victim))))
  (pty/write t "K")
  (read-until t (shows? "y/N"))
  (pty/write t "y")
  (check "y stops it with SIGTERM" (and (read-until t (shows? "sent SIGTERM to victim")) (= 143 (:exit (deref victim 30000 nil)))))
  (pty/write t "q")
  (let [after (read-until t (fn [s] (re-find #"1049l\S*[0-9a-f:]{20,}" s)))
        modes #(last (re-seq #"[0-9a-f]+(?::[0-9a-f]+){5,}" (str %)))]
    (check "q leaves the alternate screen and gives the terminal its old modes"
           (and after (str/includes? after restored) (= (first (re-seq #"[0-9a-f]+(?::[0-9a-f]+){5,}" (str before))) (modes after)))))
  (pty/close t))
(let [t (pty/spawn [obs "top"] {:rows 24 :cols 100 :extra-env env})]
  (read-until t (shows? "victim"))
  (pty/kill t :term)
  (check "SIGTERM restores the terminal too" (read-until t (shows? restored)))
  (pty/close t))
(p/destroy-tree victim)
(fs/delete-tree tmp)
(shutdown-agents)
(println (if (zero? @failures) "obs top: all passed" (str "obs top: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
