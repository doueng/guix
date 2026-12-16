#!/usr/bin/env snabb
;; checkouts.lock (T463): which commit a sibling's line pins, the lock's
;; format, landing a bump as a Worker lands, and the loader in
;; modules/engstrand/packages/assets.scm agreeing with the bump's hash, on
;; made-up jj repos. Needs jj, git and guix; touches no real checkout.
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
          ;; Unfinished work in the person's working copy:
          _ (mk segel "layout.clj" "half-done JIT")
          wip-tip (checkouts/line-tip segel)
          _ (jj! segel "describe" "-m" "described but still in progress")
          described-tip (checkouts/line-tip segel)
          ;; T415: a Worker lands on main from a workspace of its own.
          _ (jj! segel "workspace" "add" "--name" "worker" "-r" "main" ws)
          _ (mk ws "layout.clj" "vsplit below")
          _ (jj! ws "commit" "-m" "below")
          _ (jj! ws "bookmark" "set" "main" "-r" "@-")
          landed (rev ws "@-")
          lag-tip (checkouts/line-tip segel)
          ;; The person commits on the old main too: two heads.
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

(defn land-results
  "Landing a bump on a repo whose trunk is the bookmark TRUNK: guix's is master
(T474: a bump that only knew main never moved it and was left beside it)."
  [trunk]
  (let [g (new-repo d (str "guix-" trunk))
        _ (mk g "checkouts.lock" "old")
        _ (jj! g "commit" "-m" "base")
        _ (jj! g "bookmark" "set" trunk "-r" "@-")
        c1 (checkouts/land! g (fn [ws] (spit (str ws "/checkouts.lock") "one") "[checkouts] pin one"))
        moved? (and (= c1 (rev g "@-")) (= c1 (rev g trunk)))
        on-disk (slurp (str g "/checkouts.lock"))
        ;; The person is mid-edit: their change stays put, the trunk still moves.
        _ (mk g "notes.txt" "editing")
        c2 (checkouts/land! g (fn [ws] (spit (str ws "/checkouts.lock") "two") "[checkouts] pin two"))
        after-c2 [(rev g trunk) (rev g "@-")]
        ;; The trunk moves past the person's @- (another Worker landed): the next
        ;; bump goes on the trunk, not beside it on the stale @-.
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
     [(str "a working copy with edits is left where it is; " trunk " still moves")
      (and (= [c2 c1] after-c2) (= "editing" (slurp (str g "/notes.txt"))))]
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
        bad (load (str (subs hash 0 51) (if (str/ends-with? hash "0") "1" "0")))]
    [["the loader adds the pinned tree, with modes and links, and no ignored or VCS files, and roots it"
      (and (zero? (:exit good)) (str/ends-with? path "-snabb-checkout")
           (= path (str (fs/read-link (str d "/state/guix-checkouts/snabb"))))
           (fs/executable? (str path "/run.sh")) (= "zig.scm" (str (fs/read-link (str path "/link"))))
           (not (fs/exists? (str path "/deps"))) (not (fs/exists? (str path "/.git"))))]
     ["a tree that does not match the pinned hash fails the evaluation"
      (and (not (zero? (:exit bad))) (str/includes? (:err bad) "not the pinned"))]]))

(def all-results (concat line-results lock-results (land-results "main") (land-results "master") loader-results))
(fs/delete-tree d)
(doseq [[name ok?] all-results] (println (if ok? "ok  " "FAIL") name))
(System/exit (if (every? second all-results) 0 1))
