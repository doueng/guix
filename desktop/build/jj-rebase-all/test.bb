#!/usr/bin/env snabb
;; Promise: jj-rebase-all puts every stack that can move cleanly on trunk, whole, and
;; leaves the rest exactly as it was; no change, edit or workspace is lost.
;; Each case builds a real jj repo. The oracle is the parent graph read before the run
;; (reachability, below) and plain `jj rebase` for the stacks the command left behind.
;; usage: test.bb [TRIALS]   PROP_SEED=N replays; soak with `test.bb 500`.
(require '[babashka.fs :as fs]
         '[babashka.process :as proc]
         '[clojure.set :as set]
         '[clojure.string :as str]
         '[clojure.test.check :as tc]
         '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(def bin (str root "/desktop/bin/jj-rebase-all"))
(def tmp (str (fs/canonicalize (fs/create-temp-dir {:prefix "jj-rebase-all-"}))))
(def env {"HOME" (str tmp "/home") "XDG_CONFIG_HOME" (str tmp "/config") "JJ_CONFIG" (str tmp "/jj.toml")})
(def hits (atom {}))
(def serial (atom 0))

(defn run [dir & args] (apply proc/sh {:dir (str dir) :extra-env env :in "" :continue true} args))

(defn jj [dir & args]
  (let [r (apply run dir "jj" "--no-pager" "--color=never" args)]
    (when-not (zero? (:exit r)) (throw (ex-info (str "jj " (str/join " " args) ": " (:err r)) {})))
    (:out r)))

(defn graph
  "change id -> commits; read without a snapshot, so unsaved edits stay unsaved.
  jj leaves working_copies empty while a repo has one workspace."
  [dir]
  (group-by :change
            (for [l (str/split-lines (jj dir "--ignore-working-copy" "log" "--no-graph" "-r" "all() ~ root()" "-T"
                                         (str "separate('|', change_id, commit_id, parents.map(|c| c.change_id()).join(','), empty, conflict, immutable,"
                                              " 'd' ++ description.first_line(), 'w' ++ if(working_copies, working_copies.map(|w| w.name()).join(','), if(current_working_copy, 'default'))) ++ '\n'")))
                  :when (seq l)
                  :let [[change commit parents empty conflict immutable desc wcs] (str/split l #"\|")]]
              {:change change :commit commit :parents (set (str/split parents #",")) :empty (= "true" empty)
               :conflict (= "true" conflict) :immutable (= "true" immutable) :desc (subs desc 1)
               :wcs (set (remove str/blank? (str/split (subs wcs 1) #",")))})))

(defn op-head [dir] (jj dir "--ignore-working-copy" "op" "log" "-n1" "--no-graph" "-T" "id"))

(defn closure [step from]
  (loop [seen #{} todo (set from)]
    (if (empty? todo) seen (recur (into seen todo) (set/difference (set (mapcat step todo)) seen todo)))))

(defn model
  "The stacks as sets of change ids, and trunk's own line, from the parent graph alone."
  [g trunk]
  (let [parents #(:parents (first (g %)))
        kids (reduce (fn [m [c p]] (update m p (fnil conj #{}) c)) {} (for [c (keys g) p (parents c)] [c p]))
        below (closure parents [trunk])
        line (into below (closure kids [trunk]))
        movable (closure kids (remove line (keys g)))
        near (fn [c] (filter movable (concat (parents c) (kids c))))]
    {:line (set/difference line movable)
     :stacks (loop [left movable out []]
               (if-let [c (first left)]
                 (let [s (closure near [c])] (recur (set/difference left s) (conj out s)))
                 out))}))

(def gen-case
  (gen/let [n (gen/frequency [[3 (gen/choose 1 5)] [3 (gen/choose 6 12)] [1 (gen/choose 13 25)]])
            files (gen/elements [1 2 8 30])
            merge-weight (gen/elements [0 1 4])
            near (gen/elements [1 3 30])
            commits (gen/vector (gen/hash-map :parents (gen/frequency [[4 (gen/vector (gen/choose 1 near) 1)]
                                                                       [merge-weight (gen/vector (gen/choose 1 near) 2 3)]
                                                                       [1 (gen/return [])]])
                                              :file (gen/choose 1 files) :text (gen/choose 0 3)
                                              :empty (gen/frequency [[5 (gen/return false)] [1 (gen/return true)]]))
                                n)
            trunk-at (gen/choose 0 (dec n))
            trunk (gen/frequency [[12 (gen/return "master")] [6 (gen/return "main")] [1 (gen/return nil)]])
            tag (gen/one-of [(gen/return nil) (gen/choose 0 (dec n))])
            spaces (gen/vector (gen/hash-map :at (gen/choose 0 (dec n)) :kind (gen/elements [:placeholder :described :edit])
                                             :state (gen/elements [:clean :unsaved :unsaved :stale :gone])
                                             :file (gen/choose 1 files))
                               1 4)
            aimed (gen/frequency [[1 (gen/return true)] [1 (gen/return false)]])]
    (if aimed
      ;; Random graphs seldom fork twice below trunk and join again, so half the cases end in that fork.
      {:commits (into commits (map (fn [[parents file]] {:parents parents :file file :text 9 :empty false})
                                   [[[1] 31] [[2] 32] [[1 2] 33] [[4] 34]]))
       :trunk trunk :trunk-at (+ n 3) :tag tag
       :spaces (into spaces [{:at (dec n) :kind :placeholder :state :unsaved :file 1}
                             {:at (+ n 2) :kind :described :state :unsaved :file 35}])}
      {:commits commits :trunk trunk :trunk-at trunk-at :tag tag :spaces spaces})))

(defn build!
  "The first of :spaces is the workspace the command runs in."
  [{:keys [commits trunk trunk-at tag spaces]}]
  (let [base (str tmp "/case" (swap! serial inc))
        dir (str base "/ws0")
        change (fn [d] (str/trim (jj d "log" "--no-graph" "-r" "@" "-T" "change_id")))
        _ (fs/create-dirs base)
        _ (jj base "git" "init" "ws0")
        ids (reduce (fn [ids {:keys [parents file text empty]}]
                      (let [n (count ids)
                            ps (distinct (keep #(when (<= % n) (ids (- n %))) parents))]
                        (apply jj dir "new" "-m" (str "c" n) (or (seq ps) ["root()"]))
                        (when-not empty (spit (str dir "/f" file) (str "text " text "\n")))
                        (conj ids (change dir))))
                    [] commits)
        trees (vec (map-indexed
                    (fn [i {:keys [at kind state] :as s}]
                      (let [d (str base "/ws" i) id (ids at)]
                        (if (zero? i) (jj dir "new" id) (jj dir "workspace" "add" "-r" id d))
                        (case kind :placeholder nil :described (jj d "describe" "-m" (str "w" i)) :edit (jj d "edit" id))
                        (assoc s :dir d :name (if (zero? i) "default" (str "ws" i))
                               ;; An unsaved edit to a change that others build on rewrites them too,
                               ;; and the harness could not tell that from a rebase.
                               :state (if (or (and (zero? i) (not= :unsaved state)) (and (= :edit kind) (= :unsaved state))) :clean state))))
                    spaces))]
    (when trunk (jj dir "bookmark" "create" trunk "-r" (ids trunk-at)))
    (when tag (jj dir "tag" "set" "pinned" "-r" (ids tag)))
    (doseq [{:keys [dir]} trees] (jj dir "--config" "snapshot.auto-update-stale=true" "status"))
    (doseq [{:keys [state name file] d :dir} trees]
      (case state
        :clean nil
        :gone (fs/delete-tree d)
        :unsaved (spit (str d "/f" file) (str "unsaved in " name "\n"))
        :stale (when-not (some :immutable (mapcat val (filter #(some (fn [c] ((:wcs c) name)) (val %)) (graph dir))))
                 (jj dir "--ignore-working-copy" "describe" "-m" "renamed elsewhere" "-r" (str name "@")))))
    {:dir dir :trees trees :trunk-id (ids trunk-at)}))

(defn conflicted [g cs] (reduce + (for [c cs x (g c) :when (:conflict x)] 1)))

(defn split-trunk-problem
  "Two operations that did not see each other move trunk; the command must not pick a side."
  [dir trunk trunk-id]
  (let [op (op-head dir)
        sides (take 2 (sort (keep (fn [[c xs]] (when (and (not= c trunk-id) (not (next xs))) (:commit (first xs)))) (graph dir))))]
    (when (next sides)
      (doseq [s sides] (jj dir "--at-op" op "bookmark" "set" "--allow-backwards" trunk "-r" s))
      (let [targets #(sort (str/split-lines (jj dir "--ignore-working-copy" "log" "--no-graph" "-r" (str "bookmarks(exact:'" trunk "')") "-T" "commit_id ++ '\n'")))
            before (targets)
            g (graph dir)]
        ;; jj settles two moves by itself when one side is an ancestor of the other.
        (when (= 2 (count before))
          (swap! hits update :split-trunk (fnil inc 0))
          (let [exits [(:exit (run dir bin "--dry-run")) (:exit (run dir bin))]]
            (when-not (and (= [1 1] exits) (= before (targets)) (= g (graph dir))) :split-trunk-guessed)))))))

(defn problems [{:keys [trunk] :as case}]
  (let [{:keys [dir trees trunk-id]} (build! case)
        g (graph dir)
        op (op-head dir)
        dry (run dir bin "--dry-run")
        op-after-dry (op-head dir)
        real (run dir bin)
        g2 (graph dir)
        op2 (op-head dir)
        again (run dir bin)
        op3 (op-head dir)
        {:keys [line stacks]} (model g trunk-id)
        unsaved (filter #(= :unsaved (:state %)) trees)
        holder (fn [{:keys [name]}] (some (fn [[c xs]] (when (some #((:wcs %) name) xs) c)) g))
        edited (set (map holder unsaved))
        same? (fn [cs] (every? #(or (edited %) (= (map :commit (g %)) (map :commit (g2 %)))) cs))
        on-trunk (closure (fn [c] (for [[k xs] g2 :when (some #((:parents %) c) xs)] k)) [trunk-id])
        moved? (fn [s] (every? on-trunk s))
        idle? (fn [s] (let [[x & more] (mapcat g s)]
                        (and (empty? more) (:empty x) (= "" (:desc x)) (seq (:wcs x)) (not ((:wcs x) "default")))))
        pinned? (fn [s] (some :immutable (mapcat g s)))
        {moved true stayed false} (group-by (comp boolean moved?) stacks)
        blocked (remove #(or (idle? %) (pinned? %)) stayed)
        roots (fn [s] (filter #(empty? (set/intersection s (:parents (first (g %))))) s))
        words (fn [r] (map #(-> % (str/replace #"would rebase|rebased" "V") (str/replace #"; undo.*" "")) (str/split-lines (:out r))))
        reach (fn [k n] (when n (swap! hits update k (fnil inc 0))))
        fails (filterv some?
                       (concat
                        [(when-not (= op op-after-dry) :dry-run-wrote)
                         (when-not (= (update-vals g #(map :desc %)) (update-vals g2 #(map :desc %))) :change-lost-or-forked)
                         (when-not (every? (fn [t] (or (= :gone (:state t)) (= (str "unsaved in " (:name t) "\n") (let [f (str (:dir t) "/f" (:file t))] (when (fs/exists? f) (slurp f)))))) unsaved) :edit-lost)]
                        (if (nil? trunk)
                          [(when-not (= [1 1] (map :exit [dry real])) :no-trunk-accepted)
                           (when-not (same? (keys g)) :moved-without-trunk)]
                          (concat
                           [(when-not (= [0 0 0] (map :exit [dry real again])) [:exit (map :err [dry real again])])
                            (when-not (same? line) :trunk-line-touched)
                            (when-not (every? same? stayed) :stack-half-moved)
                            (when (some #(or (idle? %) (pinned? %)) moved) :moved-what-must-stay)
                            (when-not (every? (fn [s] (every? (fn [c] (= (set/intersection s (:parents (first (g c))))
                                                                         (set/intersection s (:parents (first (g2 c))))))
                                                              s))
                                              moved) :stack-reshaped)
                            (when-not (every? (fn [s] (every? #(= #{trunk-id} (:parents (first (g2 %)))) (roots s))) moved) :root-not-on-trunk)
                            (when-not (every? #(<= (conflicted g2 %) (conflicted g %)) moved) :new-conflict)
                            (when-not (= op2 op3) :second-run-moved)
                            (when-not (= (count moved) (parse-long (or (second (re-find #"(?m)^rebased (\d+) stack" (:out real))) "0"))) :count)
                            (when-not (= (count stayed) (parse-long (or (second (re-find #", skipped (\d+)" (:out real))) "0"))) :skipped-count)
                            (when-not (or (seq unsaved) (= (words dry) (words real))) [:dry-run-differs (:out dry) (:out real)])]
                           (for [{:keys [state name] d :dir} trees :when (not (#{:gone :stale} state))
                                 :let [r (run d "jj" "status")] :when (not (zero? (:exit r)))]
                             [:workspace-stale name (:err r)])
                           (for [s blocked]
                             (do (apply jj dir "--ignore-working-copy" "rebase" "-d" trunk-id (mapcat #(vector "-s" %) (roots s)))
                                 (when-not (> (conflicted (graph dir) s) (conflicted g s)) :skipped-a-clean-stack)))
                           [(split-trunk-problem dir trunk trunk-id)]))))]
    (reach :moved (seq moved))
    (reach :several-moved (next moved))
    (reach :merge-joins-roots (some #(next (roots %)) moved))
    (reach :conflict-stays (seq blocked))
    (reach :conflict-stays-while-others-move (and (seq blocked) (seq moved)))
    (reach :pinned-stays (some pinned? stayed))
    (reach :idle-workspace-stays (some idle? stayed))
    (reach :unsaved-elsewhere-moves (some (fn [t] (and (not= "default" (:name t)) (some #(% (holder t)) moved))) unsaved))
    (fs/delete-tree (fs/parent dir))
    fails))

(def trials (parse-long (or (first *command-line-args*) "30")))

(try
  (fs/create-dirs (str tmp "/home"))
  (spit (str tmp "/jj.toml") "[user]\nname = 'Test'\nemail = 'test@example.com'\n")
  (let [r (tc/quick-check trials (prop/for-all [c gen-case] (let [p (problems c)] (or (empty? p) (throw (ex-info (pr-str p) {})))))
                          :seed (some-> (System/getenv "PROP_SEED") parse-long))
        missed (remove @hits [:moved :several-moved :merge-joins-roots :conflict-stays :conflict-stays-while-others-move
                              :pinned-stays :idle-workspace-stays :unsaved-elsewhere-moves :split-trunk])]
    (println "trials" trials "seed" (:seed r) "reached" (into (sorted-map) @hits))
    (when-not (true? (:result r))
      (println "FAIL shrunk:" (pr-str (first (:smallest (:shrunk r)))))
      (println "  " (let [e (:result (:shrunk r))] (if (instance? Throwable e) (ex-message e) (pr-str e)))))
    (when (and (true? (:result r)) (seq missed)) (println "FAIL never reached:" missed))
    (when-not (and (true? (:result r)) (empty? missed)) (System/exit 1)))
  (finally (fs/delete-tree tmp)))
