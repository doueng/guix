#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])
(def repo (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." ".."))))
(classpath/add-classpath (str repo "/desktop/lib"))
(require '[checkouts])

(def guix (or (System/getenv "GUIX") (str (System/getProperty "user.home") "/.config/guix/current/bin/guix")))

(defn mk [root rel text] (let [f (fs/path root rel)] (fs/create-dirs (fs/parent f)) (spit (str f) text) (str f)))
(defn jj! [dir & args]
  (let [{:keys [exit out err]} @(apply p/process {:dir (str dir) :out :string :err :string} "jj" "--no-pager" args)]
    (when-not (zero? exit) (throw (ex-info (str "jj " (str/join " " args) ": " err) {})))
    (str/trim out)))
(defn rev [dir r] (jj! dir "log" "--no-graph" "-r" r "-T" "commit_id"))
(defn new-repo [d name]
  (let [r (str d "/" name)]
    (fs/create-dirs r)
    (jj! r "git" "init" "--colocate")
    r))
(defn threw? [f] (try (f) false (catch clojure.lang.ExceptionInfo _ true)))

(def d (str (fs/create-temp-dir {:prefix "checkouts-test"})))

(def line-results
  (let [segel (new-repo d "segel") ws (str d "/worker")]
    (mk segel "layout.clj" "hsplit")
    (jj! segel "commit" "-m" "old")
    (jj! segel "bookmark" "set" "main" "-r" "@-")
    (let [old (rev segel "@-")
          _ (mk segel "layout.clj" "half-done JIT")
          wip-tip (checkouts/line-tip segel)
          _ (jj! segel "describe" "-m" "described but still in progress")
          described-tip (checkouts/line-tip segel)
          _ (jj! segel "workspace" "add" "--name" "worker" "-r" "main" ws)
          _ (mk ws "layout.clj" "vsplit below")
          _ (jj! ws "commit" "-m" "below")
          _ (jj! ws "bookmark" "set" "main" "-r" "@-")
          landed (rev ws "@-")
          lag-tip (checkouts/line-tip segel)
          _ (jj! segel "commit" "-m" "mine")]
      [["the working-copy change is never pinned, described or not" (= old wip-tip described-tip)]
       ["a checkout lagging main after a Worker landed pins main (T415)" (= landed lag-tip)]
       ["a line with two heads pins neither, and says so" (threw? #(checkouts/line-tip segel))]
       ["NAME@REV pins any commit" (= old (checkouts/resolve-rev segel old))]])))

(def lock-results
  (let [pins [{:name "tern" :commit (apply str (repeat 40 "a")) :sha256 (apply str (repeat 52 "0"))}
              {:name "eko" :commit (apply str (repeat 40 "b")) :sha256 (apply str (repeat 52 "1"))}]
        text (checkouts/render pins)
        real (checkouts/read-lock repo)
        hashed (atom [])
        hash-of (fn [n c] (swap! hashed conj n) (str n c))
        same (checkouts/bump pins [["tern" (:commit (first pins))]] hash-of)
        moved (checkouts/bump pins [["tern" "c"] ["eko" (:commit (second pins))]] hash-of)]
    [["the lock reads back as written, sorted by name" (= (sort-by :name pins) (checkouts/parse text))]
     ["this repo's lock pins exactly the checkouts its modules build from"
      (= (checkouts/names-in-modules (str repo "/modules")) (sort (map :name real)))]
     ["a bump to the pinned commit moves and hashes nothing" (and (empty? (:moved same)) (= pins (:pins same)))]
     ["a bump moves only what changed and says so"
      (and (= [["tern" (apply str (repeat 40 "a")) "c"]] (:moved moved)) (= ["tern"] @hashed)
           (= "[checkouts] pin tern aaaaaaaa->c" (str/replace (checkouts/describe-moves [["tern" (apply str (repeat 40 "a")) "cccccccc"]]) "cccccccc" "c")))]]))

(defn land-results [trunk]
  (let [g (new-repo d (str "guix-" trunk))
        _ (mk g "checkouts.lock" "old")
        _ (jj! g "commit" "-m" "base")
        _ (jj! g "bookmark" "set" trunk "-r" "@-")
        c1 (checkouts/land! g (fn [ws] (spit (str ws "/checkouts.lock") "one") "[checkouts] pin one"))
        moved? (and (= c1 (rev g "@-")) (= c1 (rev g trunk)))
        on-disk (slurp (str g "/checkouts.lock"))
        _ (mk g "notes.txt" "editing")
        c2 (checkouts/land! g (fn [ws] (spit (str ws "/checkouts.lock") "two") "[checkouts] pin two"))
        after-c2 [(rev g trunk) (rev g "@-")]
        _ (let [ws (str d "/other-" trunk)]
            (jj! g "workspace" "add" "--name" "other" "-r" trunk ws)
            (mk ws "other.txt" "x")
            (jj! ws "commit" "-m" "[T1] other")
            (jj! ws "bookmark" "set" trunk "-r" "@-")
            (jj! g "workspace" "forget" "other"))
        tip (rev g trunk)
        c3 (checkouts/land! g (fn [ws] (spit (str ws "/checkouts.lock") "three") "[checkouts] pin three"))
        nothing (checkouts/land! g (fn [_] nil))
        errored (threw? #(checkouts/land! g (fn [_] (throw (ex-info "boom" {:die true})))))]
    [[(str "a bump lands on the line, moves " trunk ", and brings an empty working copy along")
      (and c1 moved? (= "one" on-disk))]
     [(str "a working copy with edits that do not touch the lock comes along too; " trunk " moves")
      (and (= [c2 c2] after-c2) (= "editing" (slurp (str g "/notes.txt"))))]
     [(str "a bump after " trunk " moved past @- lands on " trunk ", not beside it")
      (and c3 (= c3 (rev g trunk)) (= tip (rev g (str c3 "-"))))]
     ["nothing to bump or an error commits nothing, and no bump workspace is left behind"
      (and (nil? nothing) errored (= ["default"] (str/split-lines (jj! g "workspace" "list" "-T" "name ++ \"\\n\""))))]]))

(def loader-results
  (let [s (new-repo d "snabb")
        _ (mk s "zig.scm" "zig")
        _ (fs/set-posix-file-permissions (mk s "run.sh" "#!/bin/sh") "rwxr-xr-x")
        _ (fs/create-sym-link (fs/path s "link") "zig.scm")
        _ (do (mk s "deps/ignored" "x") (mk s ".gitignore" "/deps\n"))
        _ (jj! s "commit" "-m" "one")
        commit (rev s "@-")
        hash (checkouts/tree-hash guix s commit)
        load (fn [h]
               (let [script (str d "/load.scm")]
                 (spit script (str "(use-modules (engstrand packages assets))"
                                   "(display (pinned-checkout \"snabb\" " (pr-str commit) " " (pr-str h) "))"))
                 @(p/process {:out :string :err :string :extra-env {"CHECKOUTS_GIT" s "XDG_STATE_HOME" (str d "/state")}}
                             guix "repl" "-L" (str repo "/modules") "--" script)))
        good (load hash)
        path (str/trim (:out good))
        bump-load (fn [entries]
                    (let [script (str d "/bump.scm")]
                      (spit script (checkouts/store-script entries))
                      @(p/process {:out :string :err :string :extra-env {"CHECKOUTS_GIT" s "XDG_STATE_HOME" (str d "/state")}}
                                  guix "repl" "-L" (str repo "/modules") "--" script)))
        one (bump-load [["snabb" commit hash]])
        two (bump-load [["snabb" commit hash] ["eko" commit hash]])
        bad (load (str (subs hash 0 51) (if (str/ends-with? hash "0") "1" "0")))]
    [["the loader adds the pinned tree, with modes and links, and no ignored or VCS files, and roots it"
      (and (zero? (:exit good)) (str/ends-with? path "-snabb-checkout")
           (= path (str (fs/read-link (str d "/state/guix-checkouts/snabb"))))
           (fs/executable? (str path "/run.sh")) (= "zig.scm" (str (fs/read-link (str path "/link"))))
           (not (fs/exists? (str path "/deps"))) (not (fs/exists? (str path "/.git"))))]
     ["a tree that does not match the pinned hash fails the evaluation"
      (and (not (zero? (:exit bad))) (str/includes? (:err bad) "not the pinned"))]
     ["checkouts bump loads one or several moved pins and prints each store path (T526)"
      (and (zero? (:exit one)) (= [path] (str/split-lines (str/trim (:out one))))
           (zero? (:exit two)) (= 2 (count (str/split-lines (str/trim (:out two)))))
           (str/ends-with? (last (str/split-lines (str/trim (:out two)))) "-eko-checkout"))]]))

(def switch-batch-results
  (let [a (apply str (repeat 40 "a"))
        b (apply str (repeat 40 "b"))
        c (apply str (repeat 40 "c"))
        d1 (apply str (repeat 40 "d"))
        h1 (apply str (repeat 52 "0"))
        h2 (apply str (repeat 52 "1"))
        repo-pins [{:name "segel" :commit a :sha256 h1}
                   {:name "tern" :commit c :sha256 h1}
                   {:name "snabb" :commit d1 :sha256 h1}]
        built-pins [{:name "segel" :commit b :sha256 h2}
                    {:name "tern" :commit a :sha256 h2}
                    {:name "snabb" :commit d1 :sha256 h1}]
        merged (checkouts/merge-built-pins repo-pins built-pins (fn [n from to] (= [n from to] ["segel" a b])))
        ;; land-for-switch! tests
        g (new-repo d "guix-switch-batch")
        _ (mk g "checkouts.lock" "old")
        _ (jj! g "commit" "-m" "base")
        _ (jj! g "bookmark" "set" "master" "-r" "@-")
        ;; Non-empty default@ editing another file gets rebased cleanly onto the batched pin commit
        _ (mk g "notes.txt" "wip-notes")
        r1 (checkouts/land-for-switch! g (fn [ws] (spit (str ws "/checkouts.lock") "batched") "[checkouts] pin segel, tern"))
        r1-lock (slurp (str g "/checkouts.lock"))
        r1-notes (slurp (str g "/notes.txt"))
        ;; Manual edit to checkouts.lock in default@ is never overwritten
        _ (mk g "checkouts.lock" "manual-pin")
        r2 (checkouts/land-for-switch! g (fn [ws] (spit (str ws "/checkouts.lock") "nope") "[checkouts] nope"))
        ;; compute-live-pins caches hashes and skips bad repos
        s (new-repo d "live-segel")
        _ (mk s "a.zig" "v1")
        _ (jj! s "commit" "-m" "v1")
        v1 (rev s "@-")
        _ (mk s "a.zig" "v2")
        _ (jj! s "commit" "-m" "v2")
        v2 (rev s "@-")
        hashed (atom [])
        live1 (checkouts/compute-live-pins [{:name "segel" :commit v1 :sha256 h1}]
                                           [{:name "segel" :commit v2 :sha256 h2}]
                                           (fn [_] s)
                                           (fn [n k] (swap! hashed conj [n k]) "newhash"))
        live2 (checkouts/compute-live-pins [{:name "segel" :commit v1 :sha256 h1}]
                                           []
                                           (fn [_] s)
                                           (fn [n k] (swap! hashed conj [n k]) h2))]
    [["merge-built-pins advances only ancestor-verified pins and keeps manual/diverged pins"
      (and (= [["segel" a b]] (:moved merged))
           (= b (:commit (first (:pins merged))))
           (= c (:commit (second (:pins merged)))))]
     ["land-for-switch! lands one batched pin commit and rebases non-empty default@ preserving other edits"
      (and (= :landed (:status r1))
           (:rebased? r1)
           (= (:commit r1) (rev g "master"))
           (= (:commit r1) (rev g "@-"))
           (= "batched" r1-lock)
           (= "wip-notes" r1-notes))]
     ["land-for-switch! refuses to overwrite manual checkouts.lock edits in default@"
      (and (= :local-edits (:status r2))
           (= "manual-pin" (slurp (str g "/checkouts.lock"))))]
     ["compute-live-pins reuses cached hashes and hashes only uncached moves"
      (and (= [["segel" v1 v2]] (:changed live1))
           (= h2 (:sha256 (first (:pins live1))))
           (= [["segel" v2]] @hashed)
           (= h2 (:sha256 (first (:pins live2)))))]]))

(def override-results
  (let [alt (str d "/alt-checkouts.lock")
        s (new-repo d "override-snabb")
        _ (mk s "x.scm" "ok")
        _ (jj! s "commit" "-m" "one")
        commit (rev s "@-")
        hash (checkouts/tree-hash guix s commit)
        _ (spit alt (checkouts/render [{:name "snabb" :commit commit :sha256 hash}]))
        script (str d "/override.scm")
        _ (spit script "(use-modules (engstrand packages assets)) (display (checkout-dir \"UNUSED_VAR\" \"snabb\"))")
        res @(p/process {:out :string :err :string
                         :extra-env {"CHECKOUTS_LOCK" alt "CHECKOUTS_GIT" s "XDG_STATE_HOME" (str d "/state2")}}
                        guix "repl" "-L" (str repo "/modules") "--" script)]
    [["CHECKOUTS_LOCK overrides repo checkouts.lock in assets.scm"
      (and (zero? (:exit res)) (str/ends-with? (str/trim (:out res)) "-snabb-checkout"))]]))

(defn- bump-world
  "Run OPS against a scratch repo whose person drafts notes.txt or the lock,
  commits, or lands a bump with checkouts/land!. Returns the problems found and
  the states reached. The model: both sides write the whole one-line lock, so
  the person's copy conflicts with a bump exactly when it has a lock draft."
  [n ops]
  (let [g (new-repo d (str "bump-prop-" n))]
    (mk g "checkouts.lock" "old")
    (jj! g "commit" "-m" "base")
    (jj! g "bookmark" "set" "master" "-r" "@-")
    (reduce
     (fn [{:keys [drafts] :as w} [i [kind b]]]
       (case kind
         :notes (let [t (str "notes " i " " b)] (mk g "notes.txt" t) (assoc-in w [:drafts "notes.txt"] t))
         :lock (let [t (str "manual " i " " b)] (mk g "checkouts.lock" t) (assoc-in w [:drafts "checkouts.lock"] t))
         :commit (do (jj! g "commit" "-m" "person") (assoc w :drafts {}))
         :bump (let [before (rev g "@-")
                     ;; A person commit beside a kept copy gives the line two heads, which land! refuses by design.
                     c (try (checkouts/land! g (fn [ws] (spit (str ws "/checkouts.lock") (str "pin " i)) (str "[checkouts] pin " i)))
                            (catch clojure.lang.ExceptionInfo e (if (:heads (ex-data e)) ::two-heads (throw e))))
                     clash? (contains? drafts "checkouts.lock")
                     dirty? (seq drafts)
                     parent (rev g "@-")
                     problems (cond-> []
                                (seq (jj! g "log" "--no-graph" "-r" "default@ & conflicts()" "-T" "commit_id")) (conj :conflicted-copy)
                                (not= c (rev g "master")) (conj :trunk-not-moved)
                                (and clash? (not= before parent)) (conj :clashing-copy-moved)
                                (and (not clash?) (not= c parent)) (conj :clean-copy-left)
                                (some (fn [[f t]] (not= t (slurp (str g "/" f)))) drafts) (conj :draft-lost))]
                 (if (= ::two-heads c)
                   (reduced w)
                   (cond-> (update w :problems into (map #(vector % i) problems))
                     (and dirty? (not clash?) (= c parent)) (update :reached conj :dirty-moved)
                     (and clash? (= before parent)) (update :reached conj :clash-kept))))))
     {:drafts {} :problems [] :reached #{}}
     (map-indexed vector ops))))

(def property-results
  ;; Swarm: each case draws its own weights, so some cases pile up drafts and others bump on a clean copy.
  (let [seed (or (some-> (System/getenv "CHECKOUTS_PROP_SEED") parse-long) (System/currentTimeMillis))
        r (java.util.Random. seed)
        cases (for [n (range 6)]
                (let [weights (zipmap [:notes :lock :commit :bump] (repeatedly #(inc (.nextInt r 4))))
                      pick (fn [] (let [x (.nextInt r (reduce + (vals weights)))]
                                    (loop [[[k w] & more] (seq weights) x x] (if (< x w) k (recur more (- x w))))))]
                  (vec (concat (for [_ (range (+ 3 (.nextInt r 8)))] [(pick) (.nextInt r 100)])
                               [[:bump 0]]))))
        runs (map-indexed bump-world (concat [[[:notes 1] [:bump 0] [:lock 2] [:bump 0]]] cases))
        bad (first (keep-indexed (fn [i w] (when (seq (:problems w)) [i (:problems w)])) runs))
        reached (reduce into #{} (map :reached runs))]
    (when bad (println "checkouts bump property failed; replay: CHECKOUTS_PROP_SEED=" seed "case" bad))
    [["a bump moves the person's copy when its edits do not clash, keeps it when they do, and never loses or conflicts them" (nil? bad)]
     ["the property reached a moved copy with edits and a kept clashing one" (= #{:dirty-moved :clash-kept} reached)]]))

(def all-results (concat line-results lock-results (land-results "main") (land-results "master")
                         loader-results switch-batch-results override-results property-results))
(fs/delete-tree d)
(doseq [[name ok?] all-results] (println (if ok? "ok  " "FAIL") name))
(System/exit (if (every? second all-results) 0 1))
