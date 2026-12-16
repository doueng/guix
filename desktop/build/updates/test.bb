#!/usr/bin/env snabb
(require '[babashka.fs :as fs] '[clojure.string :as str] '[clojure.test :refer [deftest is run-tests]])
(load-file (str (fs/path (fs/parent *file*) "../../bin/updates")))
(alias 'u 'updates)

(def now (java.time.Instant/parse "2026-11-10T12:00:00Z"))
(def a (apply str (repeat 40 "a")))
(def b (apply str (repeat 40 "b")))
(def c (apply str (repeat 40 "c")))

(deftest compare-links-run-from-current-to-latest
  (is (= "https://github.com/o/r/compare/aaa...bbb" (u/compare-url "https://github.com/o/r.git" "aaa" "bbb")))
  (is (= "https://git.sr.ht/~o/r/log/bbb" (u/compare-url "https://git.sr.ht/~o/r" "aaa" "bbb")))
  (is (= "https://github.com/o/r/compare/aaa...bbb"
         (u/changelog {:compare "https://github.com/o/r" :current "aaa" :latest "bbb"})))
  (is (= "https://x/notes" (u/changelog {:changelog "https://x/notes" :current "1" :latest "2"}))))

(deftest a-row-links-the-installed-commit-even-after-the-cache-was-written
  (let [cache {:refreshed {"upstream" "2026-11-10T11:00:00Z"}
               :latest {["upstream" "p"] {:latest b :compare "https://github.com/o/p.git" :current a}}}
        [item] (u/with-latest cache [{:source "upstream" :name "p" :current c}])
        [[_ _ current latest url]] (u/table-rows [item])]
    (is (= [(subs c 0 12) (subs b 0 12)] [current latest]))
    (is (= (str "https://github.com/o/p/compare/" c "..." b) url))
    (is (not= (subs c 0 12) latest) "a shown row never compares a commit with itself")
    (is (= {"upstream" "pins changed"} (u/stale-sources cache [item] now)))))

(deftest an-up-to-date-row-shows-no-link
  (let [[[_ _ _ latest url]] (u/table-rows (u/with-latest {:latest {["skills" "d"] {:latest a :compare "https://github.com/d/d" :current a}}}
                                                          [{:source "skills" :name "d" :current a}]))]
    (is (= ["=" ""] [latest url]))))

(deftest the-cache-says-when-it-needs-a-refresh
  (let [items [{:source "pi" :name "x" :current "1"} {:source "skills" :name "d" :current a}]
        fresh {:refreshed {"pi" "2026-11-10T11:00:00Z" "skills" "2026-11-10T11:00:00Z"}
               :latest {["pi" "x"] {:latest "2" :current "1"} ["skills" "d"] {:latest b :current a}}}]
    (is (= {} (u/stale-sources fresh items now)))
    (is (= {"pi" "cached 1d 2h ago"}
           (u/stale-sources (assoc-in fresh [:refreshed "pi"] "2026-11-09T10:00:00Z") items now)))
    (is (= {"pi" "failed last time"} (u/stale-sources (assoc-in fresh [:latest ["pi" "x"] :error] "boom") items now)))
    (is (= {"skills" "new items"} (u/stale-sources (update fresh :latest dissoc ["skills" "d"]) items now)))
    (is (= {"skills" "cached by an older updates"}
           (u/stale-sources (update-in fresh [:latest ["skills" "d"]] dissoc :current) items now)))
    (is (= {"skills" "never refreshed" "pi" "never refreshed"} (u/stale-sources {:latest {}} items now)))
    (is (= {} (u/stale-sources {:latest {}} [{:source "pi" :name "?" :error "boom"}] now))
        "a source whose inventory failed is not refreshed")
    (is (= "2026-11-09T10:00:00Z" (u/cached-at {:refreshed-at "2026-11-09T10:00:00Z"} "pi")) "an old cache's stamp")))

(deftest ages-read-at-a-glance
  (is (= "7m" (u/age "2026-11-10T11:53:00Z" now)))
  (is (= "1h 28m" (u/age "2026-11-10T10:32:00Z" now)))
  (is (= "2d 0h" (u/age "2026-11-08T12:00:00Z" now))))

(deftest a-hand-updated-package-reads-its-own-version
  (is (= "1.4.0" (u/hand-version "(define-public zig\n (package (version \"0.17.0\")))\n(define-public ghostty\n  (package\n    (name \"ghostty\")\n    (version \"1.4.0\")))" "ghostty")))
  (is (re-matches #"\d+(\.\d+)+" (:current (first (u/hand-items)))) "ghostty.scm as checked in"))

(deftest a-file-with-several-release-downloads-is-not-bumped-blind
  ;; T450: quint.scm pins quint, its evaluator and Apalache.  github-item bumped the
  ;; evaluator to quint's release tag and wrote Apalache's hash over the evaluator's.
  (let [file (str (fs/create-temp-file {:suffix ".scm"}))]
    (spit file (str "(define tool-evaluator-version \"v0.8.0\")\n"
                    "(uri \"https://github.com/o/tool/releases/download/evaluator%2F\" v)\n"
                    "(define-public dep (package (uri \"https://github.com/o/dep/releases/download/v\")))\n"
                    "(define-public tool (package (version \"0.34.0\") (uri \"https://github.com/o/tool/releases/download/v\")))\n"))
    (is (nil? (u/github-item file)))
    (fs/delete file))
  (is (not-any? (comp #{"quint" "zig-perf"} :name) (u/github-items)) "quint.scm and zig-perf.scm as checked in")
  (is (= "0.34.0" (:current (first (filter #(= "quint" (:name %)) (u/hand-items)))))
      "quint still reports new releases, for a bump by hand"))

(deftest a-vendor-pin-reads-its-channel-version-commit-and-hash
  (let [{:keys [channel current commit hash]} (:rex (into {} (map (juxt (comp keyword :name) identity)) (u/vendor-items)))]
    (is (= "stable" channel) "rex.scm follows the channel install.sh installs")
    (is (re-matches #"\d+\.\d+\.\d+.*" current))
    (is (re-matches #"[0-9a-f]{40}" commit))
    (is (re-matches #"[0-9a-z]{52}" hash))))

(deftest a-vendor-bump-checks-the-published-sha256-before-it-pins
  (let [dir (fs/create-temp-dir)
        file (str (fs/path dir "rex.scm"))
        text (str "(define rex-version \"1.0.0\")\n(define rex-commit \"" a "\")\n#:hash \"" (apply str (repeat 52 "0")) "\"\n")
        item (merge (u/vendor-pin text "rex") {:name "rex" :file file})
        bytes "the artifact"
        bump! (fn [sha256]
                (with-redefs [u/in-repo identity
                              u/vendor-release (fn [_] {:latest "1.0.1" :latest-commit b :url "u" :sha256 sha256})
                              u/download! (fn [_ path] (spit path bytes))
                              u/guix-hash (fn [_] (apply str (repeat 52 "1")))]
                  (u/vendor-bump! item)))]
    (spit file text)
    (is (thrown-with-msg? Exception #"does not match" (bump! (apply str (repeat 64 "0")))))
    (is (= text (slurp file)) "a mismatched download pins nothing")
    (let [tmp (str (fs/path dir "x"))] (spit tmp bytes) (bump! (u/sha256-hex tmp)))
    (is (= (str "(define rex-version \"1.0.1\")\n(define rex-commit \"" b "\")\n#:hash \"" (apply str (repeat 52 "1")) "\"\n")
           (slurp file)))
    (fs/delete-tree dir)))

(deftest a-release-that-does-not-build-is-left-as-it-was-and-the-rest-go-on
  (let [file (str (fs/create-temp-file {:suffix ".scm"}))
        built (atom [])]
    (spit file "before")
    (with-redefs [u/latest-file file
                  u/latest-build! (fn [name]
                                    (swap! built conj name)
                                    (when (= name "bad") (throw (ex-info "bad does not build" {}))))]
      (let [e (try (u/each-latest! (fn [{:keys [name]}] (spit file (str (slurp file) " " name)))
                                   [{:name "good"} {:name "bad"} {:name "also"}])
                   nil
                   (catch Exception e e))]
        (is (= ["good" "bad" "also"] @built))
        (is (= "before good also" (slurp file)) "bad's edit is undone, the others stay")
        (is (str/includes? (ex-message e) "bad") "the failure names the package")
        (is (:partial (ex-data e)) "the prebuild still runs for the others")))
    (fs/delete file)))

(deftest corrupt-cache-falls-back-cleanly
  (let [f (str (fs/create-temp-file {:prefix "updates-bad-cache-" :suffix ".edn"}))]
    (try
      (spit f "{:latest {")
      (with-redefs [u/cache-file f]
        (is (= {:latest {}} (u/read-cache))))
      (finally (fs/delete-if-exists f)))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
