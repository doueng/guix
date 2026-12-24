#!/usr/bin/env snabb
;; Mechanical test-hygiene ratchet invoked by ./check.sh:
;; 1. Fails if unapproved (with-redefs / with-redefs-fn) or (Thread/sleep) calls
;;    across test/ exceed the post-pruning ceiling. Only justified external-transport
;;    seams may opt out with `; test-hygiene: ok, <reason>` on the same or preceding line.
;; 2. Fails if any .qnt file under verify/quint/ is not referenced in verify/quint/checks.edn.
;; 3. Fails if an ok marker excuses nothing on its own line or the next.
;; Every run passes its own self-test first.
(require '[babashka.fs :as fs]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

;; Post-pruning baseline ceilings (ratchet: lower when removing mocks/sleeps, never raise).
(def max-with-redefs 57)
(def max-thread-sleep 106)

(def ^:private ok-marker-re #";\s*test-hygiene:\s*ok,\s*\S+")
(def ^:private with-redefs-re #"\((?:[a-zA-Z0-9._-]+/)?with-redefs(?:-fn)?(?=[\s\[\{]|$)")
(def ^:private thread-sleep-re #"\((?:java\.lang\.)?Thread/sleep(?=[\s\(]|$)")

(defn- strip-comment
  "Remove trailing ; comment outside double-quoted strings."
  [line]
  (let [n (count line)]
    (loop [i 0 in-str? false esc? false]
      (if (>= i n)
        line
        (let [ch (.charAt ^String line i)]
          (cond
            esc? (recur (inc i) in-str? false)
            (and in-str? (= ch \\)) (recur (inc i) true true)
            (= ch \") (recur (inc i) (not in-str?) false)
            (and (not in-str?) (= ch \;)) (subs line 0 i)
            :else (recur (inc i) in-str? false)))))))

(defn- hits? [line]
  (let [code (strip-comment line)]
    (boolean (or (re-find with-redefs-re code) (re-find thread-sleep-re code)))))

(defn- stale-markers
  "1-based lines whose ok marker excuses nothing: neither its own line nor the
  next holds a with-redefs or Thread/sleep. An opt-out outlives the call it
  excused when the call moves or goes, and would then hide the next one."
  [lines]
  (let [lines (vec lines)]
    (for [[i line] (map-indexed vector lines)
          :when (and (re-find ok-marker-re line)
                     (not (hits? line))
                     (not (hits? (get lines (inc i) ""))))]
      (inc i))))

(defn- scan-lines
  "Return {:with-redefs [...] :thread-sleep [...]} of unapproved 1-based line numbers."
  [lines]
  (loop [idx 0 prev "" wr [] ts []]
    (if (>= idx (count lines))
      {:with-redefs wr :thread-sleep ts :stale (stale-markers lines)}
      (let [line (nth lines idx)
            code (strip-comment line)
            approved? (boolean (or (re-find ok-marker-re line)
                                   (re-find ok-marker-re prev)))
            wr-hits (if approved? 0 (count (re-seq with-redefs-re code)))
            ts-hits (if approved? 0 (count (re-seq thread-sleep-re code)))]
        (recur (inc idx)
               line
               (into wr (repeat wr-hits (inc idx)))
               (into ts (repeat ts-hits (inc idx))))))))

(defn- test-files [root]
  (->> (fs/glob (fs/path root "test") "**.{clj,cljc,bb}")
       (map str)
       (remove #(str/ends-with? % "/test/test_hygiene.bb"))
       sort))

(defn check-test-hygiene
  "Check test/ ratchet ceilings and verify/quint/checks.edn linkage under ROOT.
  Returns {:ok? bool :with-redefs n :thread-sleep n :unlinked [...] :problems [...]}."
  [root & {:keys [wr-cap ts-cap] :or {wr-cap max-with-redefs ts-cap max-thread-sleep}}]
  (let [per-file (for [f (test-files root)
                       :let [res (scan-lines (str/split-lines (slurp f)))]]
                   (assoc res :file (str (fs/relativize root f))))
        stale (vec (for [{:keys [file stale]} per-file n stale] (str file ":" n)))
        wr-total (reduce + 0 (map (comp count :with-redefs) per-file))
        ts-total (reduce + 0 (map (comp count :thread-sleep) per-file))
        quint-dir (fs/path root "verify" "quint")
        checks-file (fs/path quint-dir "checks.edn")
        referenced (if (fs/exists? checks-file)
                     (set (keep :file (edn/read-string (slurp (str checks-file)))))
                     #{})
        qnt-files (if (fs/exists? quint-dir)
                    (->> (fs/glob quint-dir "**.qnt")
                         (map #(str (fs/relativize quint-dir %)))
                         sort)
                    [])
        unlinked (vec (remove referenced qnt-files))
        problems (cond-> []
                   (> wr-total wr-cap)
                   (conj (str "with-redefs count " wr-total " exceeds ratchet ceiling " wr-cap
                              " (remove internal mocks, or annotate external-transport seams with `; test-hygiene: ok, <reason>`)"))
                   (> ts-total ts-cap)
                   (conj (str "Thread/sleep count " ts-total " exceeds ratchet ceiling " ts-cap
                              " (use virtual clocks/step-pass!/wait-for, or annotate `; test-hygiene: ok, <reason>`)"))
                   (seq stale)
                   (conj (str "test-hygiene ok marker(s) that excuse nothing on their line or the next; remove them: "
                              (str/join ", " stale)))
                   (seq unlinked)
                   (conj (str "unlinked .qnt spec(s) under verify/quint/ not in checks.edn: " (str/join ", " unlinked))))]
    {:ok? (empty? problems)
     :with-redefs wr-total
     :thread-sleep ts-total
     :wr-cap wr-cap
     :ts-cap ts-cap
     :unlinked unlinked
     :stale stale
     :problems problems}))

(defn- self-test! []
  (let [tmp (fs/create-temp-dir {:prefix "varv-hygiene-selftest-"})]
    (try
      (fs/create-dirs (fs/path tmp "test"))
      (fs/create-dirs (fs/path tmp "verify" "quint"))
      (spit (str (fs/path tmp "verify" "quint" "checks.edn")) (pr-str [{:file "linked.qnt"}]))
      (spit (str (fs/path tmp "verify" "quint" "linked.qnt")) "module linked {}")
      (spit (str (fs/path tmp "test" "a_test.clj"))
            (str ";; (with-redefs [ignored 1]) and (Thread/sleep 10) in comments\n"
                 "(with-redefs [ext/send (constantly :ok)] ; test-hygiene: ok, external transport\n"
                 "  :ok)\n"
                 "; test-hygiene: ok, external socket drain\n"
                 "(Thread/sleep 5)\n"))
      (let [ok (check-test-hygiene (str tmp) :wr-cap 0 :ts-cap 0)]
        (assert (:ok? ok) (str "expected clean pass with comments + ok markers, got: " (pr-str ok))))
      (spit (str (fs/path tmp "test" "b_test.clj"))
            "(with-redefs [foo/bar 1] (Thread/sleep 10))\n")
      (spit (str (fs/path tmp "verify" "quint" "orphan.qnt")) "module orphan {}")
      (spit (str (fs/path tmp "test" "c_test.clj"))
            "; test-hygiene: ok, the call it excused moved away\n(do :nothing)\n")
      (let [bad (check-test-hygiene (str tmp) :wr-cap 0 :ts-cap 0)]
        (assert (not (:ok? bad)) "expected violation")
        (assert (= 1 (:with-redefs bad)))
        (assert (= 1 (:thread-sleep bad)))
        (assert (= ["orphan.qnt"] (:unlinked bad)))
        (assert (= ["test/c_test.clj:1"] (:stale bad)) (pr-str (:stale bad)))
        (assert (= 4 (count (:problems bad)))))
      (println "test_hygiene: self-test ok")
      (finally (fs/delete-tree tmp)))))

(let [root (str (fs/parent (fs/parent (fs/real-path *file*))))]
  ;; The checker passes its own cases before it judges the tree, so a broken
  ;; checker cannot report a clean tree (rattle's devloop.sh --cases).
  (self-test!)
  (when-not (some #{"--self-test"} *command-line-args*)
    (let [{:keys [ok? with-redefs thread-sleep wr-cap ts-cap problems]} (check-test-hygiene root)]
      (if ok?
        (println (format "test_hygiene: ok (with-redefs %d/%d, Thread/sleep %d/%d, all .qnt linked)"
                         with-redefs wr-cap thread-sleep ts-cap))
        (do (doseq [p problems] (binding [*out* *err*] (println "test_hygiene: FAIL:" p)))
            (System/exit 1))))))
