#!/usr/bin/env snabb
;; Replay a failure with BYGG_SEED=<the seed it prints>.
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[babashka.process :as p]
         '[clojure.string :as str] '[snabb.pty :as pty]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen] '[clojure.test.check.properties :as prop])
(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[bygg])

(def failures (atom 0))
(defn check [name ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") name (when (and detail (not ok)) (str " - " (pr-str detail))))))

(def seed (or (some-> (System/getenv "BYGG_SEED") parse-long) (System/currentTimeMillis)))
(def reached (atom {}))
(defn reach! [suite & labels] (swap! reached update suite (fnil into #{}) (remove nil? labels)))

(defn property
  "Run PROP N times, then require that its cases reached every one of WANTED."
  [name n prop wanted]
  (let [r (tc/quick-check n prop :seed seed :max-size 60)]
    (check (str name " (BYGG_SEED=" seed ")") (true? (:pass? r))
           (or (get-in r [:shrunk :smallest]) (:fail r)))
    (let [missing (remove (get @reached name #{}) wanted)]
      (check (str name ": the cases reach " (count wanted) " situations") (empty? missing) missing))))

;; A generated Guix build, told twice: as the lines Guix prints, and as a model of
;; what is running that never sees those lines.

(def names [["hello-2.12" :build] ["gcc-toolchain-15.2.0" :build] ["module-import" :build] ["tar-1.35" :build]
            ["hello-2.12.tar.gz" :fetch] ["zig.patch" :fetch] ["segel-0.1-checkout" :fetch]
            [(str "long-" (str/join (repeat 150 "x"))) :build]])
(def hosts ["guix-builder.tailbf68ad.ts.net" "other"])

;; What Guix prints when a profile hook starts, its derivation's name, and the hook's
;; name when that is another: guix/status.scm, gnu/bootloader.scm.
(def hooks [["building fonts directory..." "fonts-dir"] ["building directory of Info manuals..." "info-dir"]
            ["running profile hook of type 'efi-bootloader-profile-hook'..." "efi-bootloader-profile" "efi-bootloader-profile-hook"]
            ["listing Emacs sub-directories..." "emacs-subdirs"] ["creating GTK+ icon theme cache..." "gtk-icon-themes"]
            ["building GHC package cache..." "ghc-package-cache"] ["building CA certificate bundle..." "ca-certificate-bundle"]
            ["generating GdkPixbuf loaders cache..." "gdk-pixbuf-loaders-cache-file"] ["generating GLib schema cache..." "glib-schemas"]
            ["building cache files for GTK+ input methods..." "gtk-im-modules"] ["building XDG desktop file cache..." "xdg-desktop-database"]
            ["building XDG MIME database..." "xdg-mime-database"] ["building TeX Live font maps..." "texlive-font-maps"]
            ["building database for manual pages..." "manual-database"] ["building package cache..." "package-cache"]])

(def gen-item
  (gen/let [[name kind] (gen/elements names) type (gen/frequency [[4 (gen/return nil)] [2 (gen/return :substitute)] [1 (gen/return :graft)] [1 (gen/return :hook)]])
              grafts (gen/choose 1 3) efi? gen/boolean]
    {:name name :type type :substitute? (= :substitute type) :kind (case type :substitute :fetch nil kind :build) :grafts grafts :efi? efi?}))

(defn typed
  "ITEM as the Ith of a build. The first may be the profile. Guix announces a graft,
  a hook and a profile without a path, so no two of those share a name: with two
  alike running, nothing tells which one ended. Nor does it with two whose derivation
  has another name, so only one hook has. A graft may share an ordinary build's."
  [i {:keys [name type grafts efi?] :as item}]
  (let [[words hook shown] (get hooks i) s (when (< 1 grafts) "s")]
    (cond
      (and (#{:graft :hook} type) (zero? i)) (assoc item :name (if efi? "efi-bootloader-profile" "profile") :type :profile :shown "profile" :words (str "building profile with " grafts " package" s "..."))
      (and (= :hook type) hook) (assoc item :name hook :shown (or shown hook) :words words)
      (#{:graft :hook} type) (let [name (if (<= 1 i 3) (first (names i)) (str "grafted-" i))]
                               (assoc item :type :graft :name name :shown (str "graft:" name) :words (str "applying " grafts " graft" s " for " name " ...")))
      :else (assoc item :shown name))))
;; Guix prints the first for every package, so it tells nobody anything; the second names a module to fix, so it must show.
(def builder-prologue "WARNING: (guile-user): imported module (guix build utils) overrides core binding `delete'")
(def builder-warning "WARNING: Use of `load' in declarative module (guix ui).  Add #:declarative? #f to your define-module invocation.")
(def gen-build
  (gen/let [n (gen/frequency [[1 (gen/choose 1 2)] [4 (gen/choose 3 40)]])
            items (gen/vector gen-item n)
            announced? gen/boolean
            weights (gen/vector (gen/choose 1 10) 5)
            steps (gen/frequency [[2 (gen/choose 0 10)] [3 (gen/choose 11 150)]])
            ops (gen/vector
                 (gen/tuple (gen/frequency [[4 (gen/elements [0 1 999 1000 1001])] [1 (gen/choose 0 90000)] [1 (gen/return 3600000)]])
                            (gen/frequency (mapv (fn [w g] [w g]) weights
                                                 [(gen/tuple (gen/return :start) (gen/choose 0 (dec n)))
                                                  (gen/tuple (gen/return :offload) (gen/choose 0 (dec n)) (gen/elements hosts))
                                                  (gen/tuple (gen/return :end) (gen/choose 0 (dec n)) (gen/frequency [[4 (gen/return true)] [1 (gen/return false)]]))
                                                  (gen/tuple (gen/return :again) (gen/choose 0 (dec n)))
                                                  (gen/tuple (gen/return :output) (gen/elements ["[1/7] CC foo.o" "checking for gcc... yes" "  /usr/include" "...." "日本語" "" builder-prologue builder-warning]))]))
                            (gen/elements [1 2 7 40 80 400]) (gen/elements [0 1 2 3 5 14 60]))
                 steps)]
    {:items (vec (map-indexed (fn [i item] (let [item (typed i item)] (assoc item :path (format "/gnu/store/%032d-%s%s" i (:name item) (if (:substitute? item) "" ".drv"))))) items))
     :announced? announced? :ops ops}))

(defn tell
  "The lines Guix prints for OP and the model after it, or nil when OP cannot
  happen now: nothing ends before it starts, or starts twice. A download that ends
  as the only job gets a progress line and a blank one, not a message, and dots without a newline
  while it runs. Only builds have output."
  [{:keys [running ended] :as model} items now [op i x]]
  (let [{:keys [path shown kind substitute? words]} (when (int? i) (items i))
        started? (contains? running i)
        url (str "downloading from https://ci.guix.gnu.org/nar/lzip/" (some-> path fs/file-name) " ...")
        start [(cond words words (not substitute?) (str "building " path "...") (even? i) (str "substituting " path "...") :else url)]]
    (case op
      ;; A profile is built from what its hooks made; the others are another profile's.
      :start (when-not (or started? (contains? ended i) (and (= :profile (:type (items i))) (some #(and (= "efi-bootloader-profile-hook" (:shown (items %))) (not (:ok? (ended %)))) (range (count items))))) [(if (and (= 1 (count running)) (:substitute? (items (key (first running))))) [(str ".." (first start))] start) (assoc-in model [:running i] {:name shown :kind kind :start now})])
      :again (when (and started? (not words)) [start model])
      :offload (when (and started? (not substitute?) (not words))
                 [[(str "offloading build of " path " to '" x "'")] (assoc-in model [:running i :host] (first (str/split x #"\.")))])
      :end (when started?
             [(cond (and substitute? x (= 1 (count running))) [url (if (even? i) "..." " foo  1.7MiB/s 00:00 | 128KiB transferred") ""]
                    (and substitute? x) [(str "substitution of " path " complete")]
                    substitute? [(str "substitution of " path " failed")]
                    x [(str "successfully built " path)]
                    :else [(str "build of " path " failed")])
              (-> model (update :running dissoc i) (assoc-in [:ended i] (assoc (running i) :ok? x)))])
      :output (when (or (empty? running) (some #(not (:substitute? (items %))) (keys running))) [[i] model]))))

(defn columns [line] (count (bygg/strip-ansi line)))
(defn rows-told
  "The running builds FRAME-LINES name."
  [frame-lines]
  (frequencies (keep #(when-let [[_ verb name host] (re-matches #" *\S+ (▶ build|↓ fetch) (\S+)(?: @(\S+))?" (bygg/strip-ansi %))]
                        [({"▶ build" :build "↓ fetch" :fetch} verb) name host])
                     frame-lines)))
(defn rows-expected [running now]
  (frequencies (for [{:keys [name kind start host]} (vals running) :when (> (- now start) 1000)]
                 [kind name (when (= :build kind) (or host "local"))])))

(let [name "the view shows what a Guix build is doing, and the summary counts it"]
  (property name 200
    (prop/for-all [{:keys [items announced? ops]} gen-build]
      (let [listing (when announced?
                      (concat ["The following derivations will be built:"] (map #(str "  " (:path %)) (remove #(or (:substitute? %) (#{:graft :hook} (:type %))) items))
                              ["12.5 MB will be downloaded:"] (map #(str "  " (:path %)) (filter :substitute? items))
                              ["The following grafts will be made:"] (map #(str "   " (:path %)) (filter #(= :graft (:type %)) items))
                              ["The following profile hooks will be built:"] (map #(str "   " (:path %)) (filter #(= :hook (:type %)) items))))
            planned (fn [kind] (if announced? (count (filter #(= kind (:kind %)) items)) 0))]
        (loop [state (reduce #(let [[state where] (bygg/step %1 0 %2)] (if (= :hide where) state (reduced nil))) bygg/initial listing)
               model {:running {} :ended {}} now 0 [[dt op width rows] & more] ops]
          (cond
            (nil? state) false
            (nil? op)
            (let [text (map bygg/strip-ansi (bygg/summary (bygg/finish state now) now 0 0 "LOG"))
                  {ok true bad false} (group-by :ok? (vals (:ended model)))
                  built (filter #(= :build (:kind %)) ok)
                  expect (cond-> []
                           (seq built) (conj (str "built " (count built) " (" (str/join ", " (map (fn [[h n]] (str h " " n)) (sort (frequencies (map #(or (:host %) "local") built))))) ")"))
                           (not= (count built) (count ok)) (conj (str "fetched " (- (count ok) (count built))))
                           (seq bad) (conj (str (count bad) " failed")))]
              (reach! name (when (seq bad) :failure) (when (< 1 (count (set (map :host built)))) :split) (when (seq (:running model)) :unfinished))
              (= expect (vec (rest (str/split (first text) #" · ")))))
            :else
            (let [now (+ now dt)
                  [told model'] (tell model items now op)
                  [state where] (reduce (fn [[state _] line] (bygg/step state now line)) [state nil] told)
                  model' (or model' model)
                  lines (bygg/frame state now 0 width rows)
                  whole (bygg/frame state now 0 400 60)
                  expected (rows-expected (:running model') now)
                  built (count (filter #(and (:ok? %) (= :build (:kind %))) (vals (:ended model'))))
                  total (planned :build)]
              (reach! name (when (seq expected) :over-a-second) (when (seq (:running model')) :running)
                      (when (> (reduce + (vals expected)) rows) :more-than-fit) (when (some #(> % 1) (vals expected)) :same-name)
                      (when (some :host (vals (:running model'))) :offloaded) (when (and told (= :again (first op))) :told-again) (when (= 3 (count told)) :download-alone)
                      (when (and told (= :end (first op))) (:type (items (second op)))))
              (if (and (<= (count lines) rows)
                       (every? #(<= (columns %) width) lines)
                       (= expected (rows-told whole))
                       (= (empty? (:running model')) (empty? whole))
                       (or (empty? whole) (not (< built total)) (str/includes? (last whole) (str "built " built "/" total)))
                       (case (when told (first op))
                         :output (= where (condp = (op 1) builder-prologue :hide builder-warning :show (if (seq (:running model)) :hide :show)))
                         :end (= where (if (op 2) :hide :show))
                         (nil :start :again :offload) (not= :show where)))
                (recur state model' now more)
                false))))))
    [:failure :split :unfinished :over-a-second :running :more-than-fit :same-name :offloaded :told-again :download-alone :graft :hook :profile]))

;; Builds recorded on this laptop. Each fixture line is the ms it came at, a tab and the
;; line.

(defn recorded [file]
  (mapcat #(let [[at line] (str/split % #"\t" 2)] (map (fn [part] [(parse-long at) part]) (bygg/parts line)))
          (str/split (slurp (str root "/desktop/build/bygg/fixtures/"   file)) #"\n")))

(defn replay
  "Every state a view of FILE goes through, and the lines it leaves on screen."
  [file]
  (reduce (fn [{:keys [state shown states]} [now line]]
            (let [[state where] (bygg/step state now line)]
              {:state state :states (conj states [now state]) :shown (cond-> shown (= :show where) (conj (bygg/strip-ansi line)))}))
          {:state bygg/initial :states [] :shown []}
          (recorded file)))

(defn lines-matching [file re] (count (distinct (keep #(re-find re (bygg/strip-ansi (second %))) (recorded file)))))

(let [{:keys [state states shown]} (replay "guix-quiet.log")]
  (check "guix-quiet.log: downloads that end without a message are counted and gone"
         (= [4 0 []] [(count (filter #(and (= :fetch (:kind %)) (:ok? %)) (vals (:done state)))) (count (:active state)) shown])
         [(:done state) (:active state) shown]))

(let [{:keys [state states shown]} (replay "guix-hooks.log")
      now (first (last states))]
  (check "guix-hooks.log: a profile and its hooks are counted by name, and none is left on screen"
         (and (= #{"profile" "info-dir" "ca-certificate-bundle" "fonts-dir" "emacs-subdirs"} (set (map :name (vals (:done state)))))
              (every? :ok? (vals (:done state))) (empty? (:active state))
              (str/includes? (first (bygg/summary (bygg/finish state now) now 0 0 "LOG")) "built 5")
              (not-any? #(re-find #"/gnu/store|\.\.\.$" %) shown))
         [(:done state) (:active state) shown]))

(doseq [file ["guix-ok.log" "guix-fail.log"]
        :let [{:keys [state states shown]} (replay file)
              now (first (last states))
              text (bygg/strip-ansi (first (bygg/summary (bygg/finish state now) now 0 0 "LOG")))
              count-of #(some-> (re-find (re-pattern %) text) second parse-long)
              frames (map (fn [[now state]] (map bygg/strip-ansi (bygg/frame state now 0 120 14))) states)
              hosts (lines-matching file #"offloading build of \S+ to")]]
  (check (str file ": the totals are those the log ends with")
         (= (map #(or % 0) [(count-of "built (\\d+)") (count-of "fetched (\\d+)") (count-of "(\\d+) failed")])
            [(lines-matching file #"successfully built \S+") (lines-matching file #"substitution of \S+ complete") (lines-matching file #"^build of \S+ failed")])
         text)
  (check (str file ": builds that went to the builder are counted there")
         (or (zero? hosts) (some (fn [f] (some #(str/includes? % "@guix-builder") f)) frames)) hosts)
  (check (str file ": nothing but messages is left on screen")
         (every? #(re-find #"(?i)fail|error|log at|build of|guix build|^hint" %) (remove #(re-find #"^/gnu/store/" %) shown)) shown)
  (check (str file ": a build shows its phase or its place while it runs")
         (some (fn [f] (some #(re-find #"▶ build \S+ .*@" %) f)) frames)))

(doseq [file ["bazel-ok.log" "bazel-test.log"]
        :let [{:keys [state states shown]} (replay file)
              now (first (last states))
              state (bygg/finish state now)
              text (bygg/strip-ansi (first (bygg/summary state now 0 0 "LOG")))
              frames (map (fn [[now state]] (map bygg/strip-ansi (bygg/frame state now 0 120 14))) states)
              hits (some #(some->> (second %) bygg/strip-ansi (re-find #"(\d+) remote cache hit") second parse-long) (recorded file))]]
  (check (str file ": the hit rate is the one Bazel ends with") (and hits (str/includes? text (str "(" hits " of "))) text)
  (check (str file ": the bar leaves no line on screen") (not-any? #(re-find #"^\s*\[[\d,]+ / |^ {4}\S.*; \d+s" %) shown)
         (filter #(re-find #"^\s*\[[\d,]+ / " %) shown))
  (check (str file ": Bazel's own messages stay on screen") (some #(str/includes? % "Build completed successfully") shown))
  (check (str file ": running actions show, and none outlives the build")
         (and (some (fn [f] (some #(str/includes? % "▶ build") f)) frames) (empty? (:active state))) (keys (:active state)))
  (check (str file ": Bazel's words about the build are not taken for actions")
         (not-any? #(re-find #"actions? running|last test|^\s|Waiting" (:name %)) (vals (:done state))) (map :name (vals (:done state)))))

;; Repainting, on a terminal small enough to scroll.

(defn screen
  "What a terminal of WIDTH by HEIGHT shows after BYTES, scrollback included,
  told from the control sequences' definitions. A character past the last column
  goes to the next line, or over the last one while autowrap is off."
  [bytes width height]
  (loop [s bytes grid [""] y 0 x 0 wrap? true]
    (let [top (max 0 (- (count grid) height))]
      (if (empty? s)
        (mapv str/trimr grid)
        (if-let [[all n op] (re-find #"^\x1b\[\??([\d;]*)([A-Za-z])" s)]
          (let [more (subs s (count all))]
            (case op
              "A" (recur more grid (max top (- y (parse-long n))) (min x (dec width)) wrap?)
              "J" (recur more (conj (subvec grid 0 y) (subs (grid y) 0 (min x (count (grid y))))) y x wrap?)
              ("h" "l") (recur more grid y x (if (= "7" n) (= "h" op) wrap?))
              "m" (recur more grid y x wrap?)))
          (let [c (first s) more (subs s 1)
                down (fn [grid] (cond-> grid (= (inc y) (count grid)) (conj "")))
                put (fn [grid y x] (update grid y #(let [line (format (str "%-" (inc x) "s") %)] (str (subs line 0 x) c (subs line (inc x))))))]
            (case c
              \return (recur more grid y 0 wrap?)
              \newline (recur more (down grid) (inc y) x wrap?)
              (cond (< x width) (recur more (put grid y x) y (inc x) wrap?)
                    wrap? (recur more (put (down grid) (inc y) 0) (inc y) 1 wrap?)
                    :else (recur more (put grid y (dec width)) y x wrap?)))))))))

(let [name "repainting keeps every line shown and only the last frame"
      gen-line (gen/fmap #(apply str %) (gen/vector (gen/elements "abcxyz") 1 30))]
  (property name 300
    (prop/for-all [width (gen/elements [1 2 9 10 11 80]) height (gen/elements [2 3 6 24])
                   steps (gen/vector (gen/tuple (gen/one-of [(gen/return []) (gen/vector gen-line 1 3) (gen/vector gen-line 20)])
                                                (gen/vector gen-line 0 8)) 1 12)]
      (let [steps (map (fn [[shown lines]] [shown (vec (take (quot height 2) lines))]) steps)
            frames (map second steps)
            bytes (apply str (map (fn [[shown lines] before] (bygg/repaint (count before) shown lines)) steps (cons [] frames)))
            wrapped (mapcat #(map str/join (partition-all width %)) (mapcat first steps))
            cut (map #(if (<= (count %) width) % (str (subs % 0 (dec width)) (last %))) (last frames))]
        (reach! name (when (> (count wrapped) height) :scrolled) (when (some (fn [[a b]] (> (count a) (count b))) (partition 2 1 frames)) :shrank)
                (when (some #(> (count %) width) (mapcat first steps)) :wrapped) (when (some #(> (count %) width) (mapcat second steps)) :too-wide)
                (when (empty? (last frames)) :no-frame-left))
        (= (concat wrapped (if (seq cut) cut [""])) (screen bytes width height))))
    [:scrolled :shrank :wrapped :too-wide :no-frame-left]))

;; The program itself, around real processes.

(def bin (str root "/desktop/bin/bygg"))
(def snabb (str (fs/which "snabb")))
(def tmp (str (fs/real-path (fs/create-temp-dir {:prefix "bygg-test-"}))))
(def state-env {"XDG_STATE_HOME" (str tmp "/state") "TERM" "xterm-256color"})
(defn logs [] (sort (map str (fs/glob (str tmp "/state/bygg") "*.log"))))

(defn drain
  "What PTY prints until it hangs up, or until it has printed UNTIL."
  ([term] (drain term nil))
  ([term until]
   (let [out (java.io.ByteArrayOutputStream.) deadline (+ (System/currentTimeMillis) 60000)]
     (loop []
       (let [text (.toString out "UTF-8")]
         (if (and until (str/includes? text until))
           text
           (if-let [chunk (when (< (System/currentTimeMillis) deadline) (pty/read term {:timeout-ms 1000}))]
             (do (.write out ^bytes chunk) (recur))
             text)))))))

(defn on-terminal [argv] (pty/spawn argv {:rows 24 :cols 80 :extra-env state-env}))

(def gen-output (gen/vector (gen/tuple (gen/elements ["1" "2"]) (gen/elements [(str "building /gnu/store/" (str/join (repeat 32 "0")) "-hello.drv...") "building something" "warning: 日本語" "" "100%" "  indented" "[1 / 2] no actions running"])) 0 40))
(defn script [output ending]
  (str (apply str (map (fn [[fd line]] (str "printf '%s\\n' '" line "' >&" fd "\n")) output)) ending "\n"))

(let [endings ["exit 0" "exit 1" "exit 126" "exit 255" "kill -9 $$" "kill -15 $$"]
      outputs (gen/generate (gen/vector gen-output (count endings)) 30 seed)
      file (str tmp "/script") out (str tmp "/out")]
  (doseq [[ending output] (map vector endings outputs)]
    (spit file (script output ending))
    (let [result #(map % [:exit :out :err])
          direct (p/sh ["sh" file])
          _ (run! fs/delete (logs))
          term (on-terminal [snabb bin "sh" file])
          _ (drain term)
          code (pty/wait term)
          logged (some-> (first (logs)) slurp str/split-lines)
          captured (on-terminal ["sh" "-c" (str "exec \"$@\" >" out) "sh" snabb bin "sh" file])
          _ (drain captured)]
      (check (str ending ": no terminal, no change") (= (result direct) (result (p/sh {:extra-env state-env} snabb bin "sh" file))))
      (check (str ending ": the exit code under a view") (= (:exit direct) code (pty/wait captured)) [(:exit direct) code])
      (check (str ending ": a captured stdout has the same bytes") (= (:out direct) (slurp out)) (slurp out))
      (check (str ending ": the log has every line but blank and redrawn ones (BYGG_SEED=" seed ")")
             (= (frequencies (for [[fd line] output :when (not (or (= "" line) (and (= "2" fd) (str/starts-with? line "["))))] line))
                (frequencies (remove str/blank? logged))) logged))))

(let [term (on-terminal [snabb bin "sh" "-c" "cut -f2- \"$0\" >&2" (str root "/desktop/build/bygg/fixtures/bazel-ok.log")])
      bytes (drain term)
      left (str/split-lines (bygg/strip-ansi bytes))]
  (check "a recorded Bazel build leaves its hit rate and no progress on a real terminal"
         (and (some #(re-find #"^ok in \S+ · bazel-remote \d+% \(\d+ of \d+\)" %) left)
              (not-any? #(re-find #"^\[[\d,]+ / " %) left)) (take-last 20 left)))

(doseq [[how argv env] [["--plain" ["--plain"] {}] ["BYGG=0" [] {"BYGG" "0"}] ["TERM=dumb" [] {"TERM" "dumb"}]]
        :let [term (pty/spawn (into [snabb bin] (into argv ["sh" "-c" "echo pid $$; test -t 1 && test -t 2 && echo terminal"]))
                              {:rows 24 :cols 80 :extra-env (merge state-env env)})
              text (drain term)]]
  (check (str how " on a terminal becomes the command itself") (= text (str "pid " (:pid term) "\r\nterminal\r\n")) text))

(doseq [[how act] [["Ctrl-C" #(pty/write % "\u0003")] ["SIGTERM" #(pty/kill % :term)] ["SIGHUP" #(pty/kill % :hup)]]
        :let [term (on-terminal [snabb bin "sh" "-c" "trap 'echo cleaned up; exit 7' INT TERM; echo ready; while :; do read -r _ || exit 9; done"])
              before (drain term "ready")
              _ (act term)
              after (drain term)]]
  (check (str how " lets the build clean up, and exits as it does")
         (and (= 7 (pty/wait term)) (str/includes? after "cleaned up")) [before after]))

(let [{:keys [exit out err]} (p/sh snabb bin (str tmp "/missing"))]
  (check "a missing command fails as in a shell" (= [127 "" (str "bygg: " tmp "/missing: command not found\n")] [exit out err]) [exit out err]))

(let [n 10
      line #(format "echo '%s /gnu/store/%032d-pkg%d.drv%s' >&2\n" %1 %2 %2 %3)
      script (str (apply str (map #(line "building" % "...") (range n))) "sleep 1.5\n" (apply str (map #(line "successfully built" % "") (range n))))
      term (pty/spawn [snabb bin "sh" "-c" script] {:rows 6 :cols 60 :extra-env state-env})
      bytes (drain term)
      left (screen (str/replace bytes "\r\r" "\r") 60 6)]
  (check "a view of more builds than a small terminal fits shows some and the count of the rest"
         (and (str/includes? bytes "▶ build pkg0") (re-find #"… \d+ more" bytes)) bytes)
  (check "and leaves only the summary behind"
         (and (re-find #"^ok in \S+ · built 10 \(local 10\)$" (first left)) (not-any? #(re-find #"▶|more" %) left)) left))

(fs/delete-tree tmp)
(println (if (zero? @failures) "bygg: all passed" (str "bygg: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
