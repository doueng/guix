(ns varv.comments-test
  "The comment gate's promise: of the comments a diff adds, it flags exactly
  those that name a thread or task, narrate the edit, hold dead code, draw a
  banner or, standing alone, repeat the names of the line they sit on; it
  flags no comment that says why, no pragma, no line of a docstring, no
  comment it only moved or left as context, nothing in prose files, and nothing
  in a file malm emit-module generated (its line 1 says so).
  The oracle is a model built from where the generator planted each fixture.
  Soak: VARV_PROPS=full snabb test (PROPS_SCALE times the trials)."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [varv.comments :as comments]
            [varv.hermetic :as hermetic]
            [varv.jj-fixture :as jj]
            [varv.props :as props]
            [varv.workflow :as wf]))

(use-fixtures :once hermetic/fixture)

(def syntax
  {:semi {:ext "clj" :open ";; " :trail " ; "}
   :hash {:ext "sh" :open "# " :trail " # "}
   :slash {:ext "ts" :open "// " :trail " // "}})

(def code
  {:semi ["(reset! sessions {})" "(swap! seen conj id)" "(let [n (count queue)] (drain! n))" "(str/join \",\" names)"]
   :hash ["mkdir -p \"$out\"" "exec snabb \"$@\"" "cp -r src \"$dest\""]
   :slash ["const total = sum(items);" "return render(view);" "if (ready) start();"]})

(def good
  "Comments that say why. Each has more than six words, so none can restate a
  line, and the later ones open like code or use a rule's trigger words."
  ["jj snapshots the working copy on every command, so read it once"
   "the kernel reuses PIDs, so compare start times as well"
   "Chrome drops the first frame after a resume; wait for the second"
   "SQLite holds the write lock until commit, so keep this short"
   "an empty list is valid here: a new thread has no replies yet"
   "return early so the lock file is released before exec"
   "skip ids previously seen; the API repeats them across pages"
   "x=1 disables retries, which the CI runners need"
   "print() flushes here, which systemd needs before the fork"
   "return early (the socket may already be closed)"
   "Windows W10 needs CRLF line endings in this file"
   "Removed entries stay in the journal until compaction runs"
   "the trunk now returns before it takes the lock"])

(def pragmas
  ["clj-kondo/ignore [:unused-binding]" "shellcheck disable=SC2086" "eslint-disable-next-line no-console"
   "SPDX-License-Identifier: MIT" "Copyright 2026 the varv authors"])

(def bad
  "Comments each rule rejects, as [rule text]."
  {:any [[:task-ref "T636: keep the comment gate fast"] [:task-ref "see W872 for the reasons"]
         [:task-ref "guards the race from T12"] [:task-ref "per follow-up (f68)"]
         [:narration "Added a retry here"] [:narration "now uses the cache instead"] [:narration "Removed the old fallback"]
         [:narration "this change moves parsing up front"] [:narration "this used to be a loop"]
         [:banner "--------------------"] [:banner "==== Helpers ===="] [:banner "********"]]
   :semi [[:dead-code "(println \"debug\" x)"] [:dead-code "(def old-limit 5)"]]
   :hash [[:dead-code "echo \"debug $x\""] [:dead-code "export PATH=/opt/bin:$PATH"]]
   :slash [[:dead-code "console.log(state);"] [:dead-code "const old = 1;"] [:dead-code "return null;"]]})

(def restating
  "[comment line] pairs where the comment only repeats the line's names."
  {:semi [["reset sessions" "(reset! sessions {})"] ["count the queue" "(count queue)"]]
   :hash [["source the env file" "source \"$env_file\""]]
   :slash [["sum the items" "const total = sum(items);"] ["fetch user data" "const userData = await fetchUser(id);"]]})

(defn- gen-item [lang kind]
  (let [bads (into (:any bad) (bad lang))]
    (case kind
      :code (gen/fmap (fn [c] [:code c]) (gen/elements (code lang)))
      :good (gen/tuple (gen/return :good) (gen/elements good) (gen/elements [:whole :trail]) (gen/elements (code lang)))
      :keep (gen/fmap (fn [t] [:keep t]) (gen/elements pragmas))
      :bad (gen/tuple (gen/return :bad) (gen/elements bads) (gen/elements [:whole :trail]) (gen/elements (code lang)))
      :restates (gen/tuple (gen/return :restates) (gen/elements (restating lang)) (gen/elements [:whole :trail]))
      :moved (gen/fmap (fn [b] [:moved b]) (gen/elements bads))
      :context (gen/fmap (fn [b] [:context b]) (gen/elements bads))
      :docstring (gen/fmap (fn [[_ t]] [:docstring t]) (gen/elements bads)))))

(def item-kinds [:code :good :keep :bad :restates :moved :context :docstring])

(defn- render
  "ITEM's diff lines in LANG as {:op :text :rule :whole?}: :rule is what the
  model expects of an added line before moves and adjacency are applied."
  [lang item]
  (let [{:keys [open trail]} (syntax lang)
        add (fn [text & kvs] (into {:op :add :text text} (apply hash-map kvs)))]
    (case (first item)
      :code [(add (second item))]
      :good (let [[_ t style c] item] [(if (= :whole style) (add (str open t) :whole? true) (add (str c trail t)))])
      :keep [(add (str open (second item)) :whole? true)]
      :bad (let [[_ [rule t] style c] item]
             [(if (= :whole style) (add (str open t) :rule rule :whole? true) (add (str c trail t) :rule rule))])
      :restates (let [[_ [t c] style] item]
                  (if (= :whole style)
                    [(add (str open t) :rule :restates-alone :whole? true) (add c)]
                    [(add (str c trail t) :rule :restates)]))
      :moved (let [line (str open (second (second item)))]
               [{:op :del :text line} (add line :rule (first (second item)) :whole? true)])
      :context [{:op :ctx :text (str open (second (second item))) :whole? true}]
      :docstring (if (= :semi lang)
                   [(add "(def doc-x \"Holds the ; T12 note,") (add (str "  " (second item) " ; ----")) (add "  and ends here.\")")]
                   [(add (first (code lang)))]))))

(def gen-case
  "Files of hunks of items. The item kinds and their weights are drawn per case."
  (gen/let [active (gen/not-empty (gen/set (gen/elements item-kinds)))
            weights (gen/vector (gen/choose 1 10) (count active))
            nfiles (gen/choose 1 4)
            files (gen/vector
                   (gen/let [lang (gen/frequency [[6 (gen/elements [:semi :hash :slash])] [1 (gen/return :prose)]])
                             deleted? (gen/frequency [[8 (gen/return false)] [1 (gen/return true)]])
                             generated (gen/frequency [[5 (gen/return nil)] [1 (gen/elements [:add :ctx])]])
                             hunks (gen/vector
                                    (gen/let [start (gen/frequency [[2 (gen/return 1)] [1 (gen/choose 2 900)]])
                                              n (gen/frequency [[3 (gen/choose 0 3)] [3 (gen/choose 4 15)] [1 (gen/choose 16 60)]])
                                              items (gen/vector (gen/frequency (mapv (fn [w k] [w (gen-item (if (= :prose lang) :semi lang) k)])
                                                                                     weights (vec active)))
                                                                n)]
                                      {:start start :items items})
                                    1 3)]
                     (cond-> {:lang lang :deleted? deleted? :hunks hunks}
                       generated (-> (assoc :generated generated) (assoc-in [:hunks 0 :start] 1))))
                   nfiles)]
    (vec (map-indexed (fn [i f] (assoc f :path (str "dir" i "/f" i "." (if (= :prose (:lang f)) "md" (:ext (syntax (:lang f))))))) files))))

(def generated-header "//! Generated by malm emit-module from x.malm. Do not edit: change the .malm.")

(defn- file-lines
  "Each hunk's diff lines; a :generated file opens its first hunk with malm's
  header, added or as context."
  [{:keys [lang hunks generated]}]
  (map-indexed (fn [i {:keys [items]}]
                 (cond->> (vec (mapcat #(render (if (= :prose lang) :semi lang) %) items))
                   (and generated (zero? i)) (into [{:op generated :text generated-header}])))
               hunks))

(defn diff-text
  "The git-format diff of CASE."
  [files]
  (str/join
   (for [{:keys [path deleted? hunks] :as f} files
         :let [hls (file-lines f)]]
     (str "diff --git a/" path " b/" path "\n--- a/" path "\n+++ " (if deleted? "/dev/null" (str "b/" path)) "\n"
          (str/join
           (for [[{:keys [start]} ls] (map vector hunks hls)]
             (str "@@ -" start "," (count ls) " +" start "," (count ls) " @@\n"
                  (str/join (for [{:keys [op text]} ls]
                              (if deleted?
                                (when-not (= :del op) (str "-" text "\n"))
                                (str ({:add "+" :del "-" :ctx " "} op) text "\n")))))))))))

(defn expected
  "The findings the model expects of CASE, as #{[path line rule]}."
  [files]
  (let [removed (set (for [f files hls (file-lines f) {:keys [op text]} hls
                           :when (or (= :del op) (and (:deleted? f) (not= :del op)))]
                       (str/trim text)))]
    (set
     (for [{:keys [path lang deleted? hunks] :as f} files
           :when (and (not deleted?) (not= :prose lang) (not (:generated f)))
           [{:keys [start]} ls] (map vector hunks (file-lines f))
           :let [new-side (vec (remove #(= :del (:op %)) ls))]
           [i {:keys [op text rule]}] (map-indexed vector new-side)
           :when (and rule (= :add op) (not (removed (str/trim text))))
           :let [alone? (not (:whole? (get new-side (dec i))))]
           :when (or (not= :restates-alone rule) alone?)]
       [path (+ start i) (if (= :restates-alone rule) :restates rule)]))))

(defn- note-reach! [files found]
  (doseq [[_ _ rule] found] (props/reached! rule))
  (doseq [f files
          ls (file-lines f)
          :let [new-side (vec (remove #(= :del (:op %)) ls))]
          [i l] (map-indexed vector new-side)]
    (props/reached! :prose-file (and (= :prose (:lang f)) (:rule l)))
    (props/reached! :deleted-file (and (:deleted? f) (:rule l)))
    (props/reached! :generated-skipped (and (:generated f) (not (:deleted? f)) (not= :prose (:lang f)) (:rule l)))
    (props/reached! :context-kept (= :ctx (:op l)))
    (props/reached! :restates-in-block (and (not (:deleted? f)) (not= :prose (:lang f))
                                            (= :restates-alone (:rule l)) (:whole? (get new-side (dec i))))))
  (props/reached! :moved-kept (some (fn [f] (some #(= :moved (first %)) (mapcat :items (:hunks f)))) files))
  (props/reached! :docstring-kept (some (fn [f] (and (= :semi (:lang f)) (some #(= :docstring (first %)) (mapcat :items (:hunks f))))) files)))

(deftest flags-exactly-the-planted-comments
  (props/check
   "comment gate" 300
   (prop/for-all [files gen-case]
     (let [found (set (map (juxt :file :line :rule) (comments/findings (diff-text files))))]
       (note-reach! files found)
       (= (expected files) found)))
   :explain (fn [files] {:missed (remove (set (map (juxt :file :line :rule) (comments/findings (diff-text files)))) (expected files))
                         :extra (remove (expected files) (map (juxt :file :line :rule) (comments/findings (diff-text files))))})
   :reach #{:task-ref :narration :banner :dead-code :restates :prose-file :deleted-file :generated-skipped
            :context-kept :restates-in-block :moved-kept :docstring-kept}))

(def ^:private legacy
  "A file on trunk whose comments the gate must not charge to the Worker: one
  stays as context, one moves to another file."
  "(ns legacy)\n;; T1234 old note\n(def a 1)\n;; this change predates the gate\n(def c 3)\n")

(defn- jj-repo!
  "A jj repo whose trunk holds `legacy`, with FILES (new files only) written
  in its working copy, the legacy file edited so one old comment is context
  and another moves into moved.clj."
  [files]
  (let [root (fs/create-temp-dir {:prefix "varv-comments"})
        dir (str (fs/path root "repo"))]
    (jj/sh! root "jj" "git" "init" dir)
    (spit (str (fs/path dir "legacy.clj")) legacy)
    (jj/sh! dir "jj" "commit" "-m" "trunk")
    (jj/sh! dir "jj" "bookmark" "create" "main" "-r" "@-")
    (spit (str (fs/path dir "legacy.clj")) "(ns legacy)\n(def a 1)\n;; this change predates the gate\n(def c 3)\n(def d 4)\n")
    (spit (str (fs/path dir "moved.clj")) "(ns moved)\n;; T1234 old note\n")
    (doseq [{:keys [path] :as f} files]
      (fs/create-dirs (fs/parent (fs/path dir path)))
      (spit (str (fs/path dir path)) (str/join (map #(str (:text %) "\n") (first (file-lines f))))))
    dir))

(def gen-new-files
  "New code files of one hunk each, no moved or context items: jj decides the
  hunks. Every other size ends the first file with a bad comment and the rest
  plant none. quick-check grows the size by one a trial, so the few trials a real
  repo affords always see the gate both pass and fail."
  (gen/fmap (fn [[files plant]]
              (if plant
                (-> files (assoc-in [0 :generated] nil) (update-in [0 :hunks 0 :items] conj plant))
                (mapv (fn [f] (update-in f [:hunks 0 :items] #(vec (remove (comp #{:bad :restates} first) %)))) files)))
            (gen/tuple
             (gen/fmap (fn [files] (mapv (fn [f] (-> f (assoc :deleted? false)
                                                  (update :lang #(if (= :prose %) :semi %))
                                                  (update :hunks (fn [[h]] [(-> h (assoc :start 1) (update :items (fn [is] (vec (remove (comp #{:moved :context} first) is)))))]))))
                                    files))
                       gen-case)
             (gen/sized (fn [size]
                          (if (odd? size)
                            (gen/fmap (fn [b] [:bad b :whole nil]) (gen/elements (:any bad)))
                            (gen/return nil)))))))

(deftest the-gate-reads-the-repo-against-trunk
  (props/check
   "comment gate on a jj repo" 10
   (prop/for-all [files gen-new-files]
     (let [files (mapv #(assoc % :path (str/replace (:path %) #"\.md$" ".clj")) files)
           dir (jj-repo! files)
           want (expected files)
           id (wf/start! :bug-fix {:cwd dir :task "comment gate" :repro "false"})
           _ (wf/attest! id "repro fails")
           _ (spit (str (fs/path (:evidence (wf/status id)) "mechanism.md")) "m")
           _ (wf/verdict! id "fresh-session" :pass "ok")
           _ (wf/attest! id "mechanism")
           at-implement (:phase (wf/status id))
           result (wf/attest! id "implemented")
           gate (first (filter #(= :comments (:kind %)) (mapcat :results (:steps result))))
           listed (slurp (:evidence gate))]
       (props/reached! :rejected (seq want))
       (props/reached! :accepted (empty? want))
       (and (= :implement at-implement)
            (= (empty? want) (:pass? gate))
            (= (count want) (:count gate))
            (every? (fn [[path line]] (str/includes? listed (str path ":" line " "))) want)
            (not (str/includes? listed "legacy.clj"))
            (not (str/includes? listed "moved.clj")))))
   :reach #{:rejected :accepted}))