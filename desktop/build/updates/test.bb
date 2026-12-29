#!/usr/bin/env snabb
(ns updates-test
  (:require [babashka.classpath :as classpath]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests testing]]))

(def repo (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." ".."))))
(classpath/add-classpath (str repo "/desktop/lib"))

(require '[updates.apply :as ap]
         '[updates.cache :as cache]
         '[updates.check :as check]
         '[updates.cli :as cli]
         '[updates.pins :as pins]
         '[updates.version :as ver])

(def now (java.time.Instant/parse "2026-12-16T12:00:00Z"))
(def sha-a (apply str (repeat 40 "a")))
(def sha-b (apply str (repeat 40 "b")))
(def sha-c (apply str (repeat 40 "c")))
(def fake-hash-0 (apply str (repeat 52 "0")))
(def fake-hash-1 (apply str (repeat 52 "1")))

(deftest version-comparison-handles-prereleases-calver-and-large-numbers
  (is (neg? (ver/version-compare "1.0.0-rc1" "1.0.0")) "prerelease sorts below final")
  (is (neg? (ver/version-compare "1.0-alpha.1" "1.0-beta.1")))
  (is (neg? (ver/version-compare "1.0-beta.1" "1.0-rc.1")))
  (is (neg? (ver/version-compare "1.0.0-rc.1" "1.0.0-rc.2")))
  (is (zero? (ver/version-compare "1.2" "1.2.0")))
  (is (neg? (ver/version-compare "2.0.2" "2.0.10")))
  (is (neg? (ver/version-compare "2026-12-01" "2026-12-16")))
  (is (neg? (ver/version-compare "1.99999999999999999999" "1.100000000000000000000")))
  (is (not (ver/newer? "1.0.0-rc1" "1.0.0")))
  (is (ver/newer? "1.0.0" "1.0.0-rc1"))
  (is (not (ver/newer? "1.4.0" "1.5.0")) "never downgrades")
  (is (ver/newer? sha-b sha-a)))

(deftest tag-parsing-anchors-prefixes-and-handles-monorepo-tags
  (is (= "1.4.4" (ver/tag->version "bun-v1.4.4" "bun-v")))
  (is (nil? (ver/tag->version "rust-v1.2.3" "v")) "anchored to start, not middle")
  (is (nil? (ver/tag->version "evaluator/v0.8.0" "v")))
  (is (= "0.34.0" (ver/tag->version "v0.34.0" "v")))
  (is (= "3.14" (ver/tag->version "3.14" "")))
  (is (= "1.4.4" (ver/tag->version "bun-v1.4.4")))
  (is (= "0.13.1" (ver/tag->version "samply-v0.13.1")))
  (is (= "2026-12-01" (ver/tag->version "release-2026-12-01")))
  (is (= "1.2.3-rc1" (ver/tag->version "v1.2.3-rc1")))
  (is (= "1.2.3" (ver/tag->version "v1_2_3"))))

(deftest pins-lock-round-trips-cleanly
  (let [raw (slurp (str repo "/pins.lock"))
        parsed (pins/parse-pins raw)
        rendered (pins/render-pins parsed)
        reparsed (pins/parse-pins rendered)]
    (is (= parsed reparsed))
    (is (>= (count (:packages parsed)) 15))
    (is (some #(= "antigravity-cli" (:name %)) (:packages parsed)))
    (is (some #(= "jujutsu" (:name %)) (:packages parsed)))
    (is (= "btop" (:var (first (:overrides (pins/parse-pins "(override\n  (name \"btop\")\n  (version \"1.4.8\")\n  (hash \"x\")\n  (repo \"aristocratos/btop\")\n  (module (gnu packages admin))\n  (var btop))\n")))))
        "override var never eats closing parens")
    (is (not-any? #(str/includes? (str (:var %)) ")") (:overrides parsed)))))

(deftest pins-mutations-are-pure-and-deterministic
  (let [p0 (pins/parse-pins (slurp (str repo "/pins.lock")))
        p1 (pins/update-package p0 "fd" #(assoc % :version "99.0.0" :hash fake-hash-1))
        p2 (pins/remove-overrides p1 ["btop"])
        p3 (pins/add-override p2 {:name "ripgrep" :version "15.0.0" :hash fake-hash-1
                                  :repo "BurntSushi/ripgrep" :module "(gnu packages rust-apps)" :var "ripgrep"})]
    (is (= "99.0.0" (:version (first (filter #(= "fd" (:name %)) (:packages p1))))))
    (is (not-any? #(= "btop" (:name %)) (:overrides p2)))
    (is (some #(= "ripgrep" (:name %)) (:overrides p3)))
    (is (thrown? Exception (pins/add-override p3 {:name "ripgrep"})))))

(deftest channels-sexp-parser-and-scoped-bumper
  (let [text (str ";; header comment\n"
                  "(list\n"
                  " (channel\n"
                  "  (commit \"" sha-a "\")\n"
                  "  (branch \"main\")\n"
                  "  (url \"https://example.org/a\")\n"
                  "  (name 'alpha))\n"
                  " (channel\n"
                  "  (name 'beta)\n"
                  "  (url \"https://example.org/b\")\n"
                  "  (branch \"master\")\n"
                  "  (introduction (make-channel-introduction \"x\" (openpgp-fingerprint \"Y\")))\n"
                  "  (commit \"" sha-a "\")))\n")
        parsed (vec (pins/parse-channels text))
        bumped (pins/bump-channels text [{:name "beta" :latest sha-b}])]
    (is (= ["alpha" "beta"] (mapv :name parsed)))
    (is (= sha-a (:commit (first (pins/parse-channels bumped)))) "alpha untouched despite identical SHA")
    (is (= sha-b (:commit (second (pins/parse-channels bumped)))) "beta bumped cleanly")
    (is (str/includes? bumped ";; header comment"))))

(deftest cache-tracks-per-item-staleness-and-prunes-dead-sources
  (let [items [{:source "package" :name "fd" :current "10.5.2"}
               {:source "package" :name "fzf" :current "0.75.0"}
               {:source "pi" :name "x" :current "1.0"}]
        fresh {:schema cache/schema-version
               :refreshed {"package" "2026-12-16T11:00:00Z" "pi" "2026-12-16T11:00:00Z" "nixpkgs" "2026-12-01T00:00:00Z"}
               :latest {["package" "fd"] {:latest "10.5.2" :current "10.5.2" :refreshed-at "2026-12-16T11:00:00Z"}
                        ["package" "fzf"] {:latest "0.75.0" :current "0.75.0" :refreshed-at "2026-12-16T11:00:00Z"}
                        ["pi" "x"] {:latest "1.1" :current "1.0" :refreshed-at "2026-12-16T11:00:00Z"}
                        ["nixpkgs" "old"] {:latest "1" :current "1"}
                        ["package" "removed-pkg"] {:latest "1" :current "1"}}}
        part-pin-changed (cache/partition-stale fresh
                                                (assoc-in items [0 :current] "10.6.0")
                                                now)
        merged (cache/merge-results fresh
                                    [{:source "package" :name "fd" :current "10.6.0" :latest "10.6.0"}]
                                    "2026-12-16T12:00:00Z"
                                    {:prune-sources {"package" #{"fd" "fzf"}}
                                     :valid-sources cli/valid-sources})
        applied (cache/record-applied fresh [{:source "pi" :name "x" :latest "1.1"}] "2026-12-16T12:00:00Z")]
    (is (empty? (:stale (cache/partition-stale fresh items now))))
    (is (= ["fd"] (mapv :name (:stale part-pin-changed))) "only the changed pin refreshes, not all packages")
    (is (not (contains? (:latest merged) ["nixpkgs" "old"])) "dead source pruned")
    (is (not (contains? (:latest merged) ["package" "removed-pkg"])) "removed item pruned")
    (is (not (contains? (:refreshed merged) "nixpkgs")))
    (is (= "1.1" (get-in applied [:latest ["pi" "x"] :current])))))

(deftest corrupt-cache-falls-back-cleanly
  (let [f (str (fs/create-temp-file {:prefix "updates-bad-cache-" :suffix ".edn"}))]
    (try
      (spit f "{:latest {")
      (is (= (cache/empty-cache) (cache/read-cache f)))
      (spit f "{:schema 1 :latest {[\"old\" \"x\"] {:latest \"1\"}}}")
      (is (= (cache/empty-cache) (cache/read-cache f)) "old schema resets cleanly")
      (finally (fs/delete-if-exists f)))))

(deftest github-picker-handles-monorepos-prereleases-tags-and-no-downgrade
  (let [monorepo {:latestRelease {:tagName "evaluator/v0.9.0" :url "https://gh/eval" :isDraft false :isPrerelease false}
                  :releases {:nodes [{:tagName "evaluator/v0.9.0" :url "https://gh/eval" :isDraft false :isPrerelease false}
                                     {:tagName "v0.35.0-rc1" :url "https://gh/rc" :isDraft false :isPrerelease true}
                                     {:tagName "v0.35.0" :url "https://gh/0.35" :isDraft false :isPrerelease false}
                                     {:tagName "v0.34.0" :url "https://gh/0.34" :isDraft false :isPrerelease false}]}}
        backport {:latestRelease {:tagName "v1.4.9" :url "https://gh/1.4.9" :isDraft false :isPrerelease false}
                  :releases {:nodes [{:tagName "v1.4.9" :url "https://gh/1.4.9" :isDraft false :isPrerelease false}]}}
        tags-only {:latestRelease nil
                   :releases {:nodes []}
                   :refs {:nodes [{:name "v2.0.0-rc1"} {:name "v1.9.0"} {:name "v1.10.0"}]}}]
    (is (= {:latest "0.35.0" :changelog "https://gh/0.35"}
           (check/pick-github-release monorepo {:repo "quint-co/quint" :prefix "v" :current "0.34.0"})))
    (is (= {:latest "2.0.0" :changelog "https://gh/1.4.9"}
           (check/pick-github-release backport {:repo "o/r" :prefix "v" :current "2.0.0"}))
        "backport marked latest does not downgrade 2.0.0 to 1.4.9")
    (is (= {:latest "1.10.0" :changelog "https://github.com/o/t/releases/tag/v1.10.0"}
           (check/pick-github-release tags-only {:repo "o/t" :prefix "v" :current "1.8.0"}))
        "tags fallback skips prerelease and picks semver max")
    (let [stray-num {:latestRelease {:tagName "v0.4.7" :url "https://gh/0.4.7" :isDraft false :isPrerelease false}
                     :releases {:nodes [{:tagName "v0.4.7" :url "https://gh/0.4.7" :isDraft false :isPrerelease false}
                                        {:tagName "123" :url "https://gh/123" :isDraft false :isPrerelease false}]}
                     :refs {:nodes [{:name "v0.4.7"} {:name "123"}]}}
          stray-tag-only {:latestRelease nil
                          :releases {:nodes []}
                          :refs {:nodes [{:name "v0.4.7"} {:name "123"}]}}
          backport-with-newer {:latestRelease {:tagName "v1.4.9" :url "https://gh/1.4.9" :isDraft false :isPrerelease false}
                               :releases {:nodes [{:tagName "v1.4.9" :url "https://gh/1.4.9" :isDraft false :isPrerelease false}
                                                  {:tagName "v2.1.0" :url "https://gh/2.1.0" :isDraft false :isPrerelease false}]}}]
      (is (= {:latest "0.4.7" :changelog "https://gh/0.4.7"}
             (check/pick-github-release stray-num {:repo "justinbarclay/parinfer-rust-emacs" :prefix nil :current "0.4.7"}))
          "stray numeric release '123' must not beat latestRelease v0.4.7")
      (is (= {:latest "0.4.7" :changelog "https://github.com/o/r/releases/tag/v0.4.7"}
             (check/pick-github-release stray-tag-only {:repo "o/r" :prefix nil :current "0.4.7"}))
          "stray dotless integer tag '123' must not beat dotted semver 0.4.7")
      (is (= {:latest "2.1.0" :changelog "https://gh/2.1.0"}
             (check/pick-github-release backport-with-newer {:repo "o/r" :prefix "v" :current "2.0.0"}))
          "when latestRelease is an older maintenance backport, newer release line still wins")
      (is (ver/compatible-version-shape? "11" "10") "dotless integer tracks dotless integer")
      (is (ver/compatible-version-shape? "0.63.2" "0.060") "dotted tracks dotted")
      (is (not (ver/compatible-version-shape? "123" "0.4.7")) "dotless integer rejected for dotted current"))))

(deftest graphql-partial-errors-isolate-broken-repo
  (let [[a->r q] (check/build-graphql-query ["good/repo" "gone/repo"])
        [_ q-tags] (check/build-graphql-query ["tags/only"] {:tags? true})
        parsed (check/parse-graphql-response
                a->r
                {:data {:r0 {:latestRelease {:tagName "v2.0.0" :url "https://gh/2" :isDraft false :isPrerelease false}}
                        :r1 nil}
                 :errors [{:path ["r1"] :message "Could not resolve to a Repository"}]})]
    (is (str/includes? q "repository(owner: \"good\", name: \"repo\")"))
    (is (not (str/includes? q "refs/tags/")) "pass 1 query skips slow refs/tags/ sort")
    (is (str/includes? q-tags "refs/tags/") "pass 2 query fetches refs/tags/ on demand")
    (is (contains? (:repos parsed) "good/repo"))
    (is (= "Could not resolve to a Repository" (get-in parsed [:errors "gone/repo"])))))

(deftest introspect-cache-and-opt-in-channel-impact
  (let [dir (fs/create-temp-dir {:prefix "updates-introspect-cache-"})
        cf (str (fs/path dir "latest.edn"))
        key-a {:schema 1 :guix "/gnu/store/g1" :profiles ["/gnu/store/p1" nil] :modules []}
        key-b (assoc key-a :profiles ["/gnu/store/p2" nil])
        payload {:installed [{:name "fd" :current "10.5.2"}] :info {"fd" {:version "10.5.2"}}}]
    (try
      (is (nil? (cache/read-introspect-cache cf key-a)))
      (cache/write-introspect-cache! cf key-a payload)
      (is (= payload (cache/read-introspect-cache cf key-a)) "matching profile key hits cache")
      (is (nil? (cache/read-introspect-cache cf key-b)) "changed profile realpath invalidates cache")
      (finally (fs/delete-tree dir))))
  (with-redefs [check/check-git-head (fn [item] (assoc item :latest sha-b :compare "https://codeberg.org/guix/guix"))] ; test-hygiene: ok, stub git ls-remote boundary
    (let [ch {:source "channel" :name "guix" :current sha-a}
          fast (check/check-channels {:impact? false :cache-data {:latest {}}} [ch])
          reused (check/check-channels {:impact? false
                                        :cache-data {:latest {["channel" "guix"] {:latest sha-b
                                                                                  :impact {"fd" {:before "1" :after "2"}}
                                                                                  :prunable []}}}}
                                       [ch])]
      (is (= sha-b (:latest (first fast))))
      (is (not (contains? (first fast) :impact)) "default refresh skips guix time-machine")
      (is (= {"fd" {:before "1" :after "2"}} (:impact (first reused)))
          "cached impact is preserved when channel commit matches"))))

(deftest github-repo-url-parser-keeps-dots-in-repo-names
  (is (= "owner/foo.nvim" (check/github-repo-from-url "git+https://github.com/owner/foo.nvim.git")))
  (is (= "owner/bar.js" (check/github-repo-from-url "https://github.com/owner/bar.js")))
  (is (= "owner/baz" (check/github-repo-from-url "git@github.com:owner/baz.git"))))

(deftest json-manifest-parser-reads-antigravity-and-rejects-unknown-formats
  (let [agy-sha (apply str (repeat 128 "f"))
        agy (check/parse-json-manifest
             {:format "antigravity" :url "https://agy/manifest"}
             {:version "1.6.0"
              :url "https://storage.googleapis.com/antigravity-public/antigravity-cli/1.6.0-99999/linux-arm/cli_linux_arm64.tar.gz"
              :sha512 agy-sha})]
    (is (= {:latest "1.6.0" :latest-build "99999" :verify-algo :sha512 :verify-digest agy-sha}
           (select-keys agy [:latest :latest-build :verify-algo :verify-digest])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unsupported json-manifest format: toml"
                          (check/parse-json-manifest {:format "toml" :url "https://example.org/stable"} {})))))

(deftest hash-url-verifies-sha256-and-sha512
  (let [tmp (fs/create-temp-file)
        payload "verified artifact bytes"]
    (try
      (spit (str tmp) payload)
      (let [s256 (ap/digest-hex :sha256 tmp)
            s512 (ap/digest-hex :sha512 tmp)]
        (with-redefs [ap/download-file! (fn [_ path] (spit path payload)) ; test-hygiene: ok, stub network download and guix-hash boundary
                      ap/guix-hash (fn [_ _] fake-hash-1)]
          (is (= fake-hash-1 (ap/hash-url! {:guix "guix"}
                                           {:name "x" :download-url "u" :verify-algo :sha256 :verify-digest s256})))
          (is (= fake-hash-1 (ap/hash-url! {:guix "guix"}
                                           {:name "x" :download-url "u" :verify-algo :sha512 :verify-digest s512})))
          (is (thrown-with-msg? Exception #"failed sha256 verification"
                                (ap/hash-url! {:guix "guix"}
                                              {:name "x" :download-url "u" :verify-algo :sha256
                                               :verify-digest (apply str (repeat 64 "0"))})))))
      (finally (fs/delete-if-exists tmp)))))

(deftest digest-hex-streams-multi-mb-files-under-small-heap
  (let [tmp (fs/create-temp-file {:prefix "updates-digest-oom-" :suffix ".bin"})
        want "bd273bf4e10ed6e305ecb7b781cb065545fce9be9f1e2968df22c3a98f82d719855aafe5ff303d14ea623a5c55e51e924e10033a92a7a6b07725d7e9692b74f5"]
    (try
      (p/shell {:out :string :err :string} "dd" "if=/dev/zero" (str "of=" tmp) "bs=1M" "count=4")
      (let [{:keys [exit out err]}
            (p/shell {:continue true :out :string :err :string
                      :extra-env {"FBB_HEAP_MB" "160"}}
                     "snabb" "-cp" (str repo "/desktop/lib")
                     "-e" (str "(require '[updates.apply :as ap]) "
                               "(print (ap/digest-hex :sha512 " (pr-str (str tmp)) "))"))]
        (is (zero? exit) (str "expected zero exit under 160 MB heap, got: " err))
        (is (= want (str/trim out))))
      (finally (fs/delete-if-exists tmp)))))

(deftest apply-each-preserves-partial-updates-and-rolls-back-failed-package
  (let [dir (fs/create-temp-dir {:prefix "updates-apply-test-"})
        pf (str (fs/path dir "pins.lock"))
        initial (pins/render-pins
                 {:packages [{:kind :package :name "good" :version "1.0.0" :hash fake-hash-0
                              :apply :pin :hash-mode :url :rebuild ["home"]
                              :check {:type :github-release :repo "o/good" :prefix "v"}}
                             {:kind :package :name "bad" :version "1.0.0" :hash fake-hash-0
                              :apply :pin :hash-mode :url :rebuild ["home"]
                              :check {:type :github-release :repo "o/bad" :prefix "v"}}]
                  :overrides [] :vendored []})]
    (try
      (spit pf initial)
      (with-redefs [ap/package-source-uri (fn [_ item] (str "https://example/" (:name item))) ; test-hygiene: ok, stub network/guix build boundary to test rollback
                    check/sh (fn [& _] fake-hash-1)
                    ap/build-expr! (fn [_ name _]
                                     (when (= name "bad")
                                       (throw (ex-info "bad failed build" {}))))]
        (let [ctx {:pins-file pf :guix "guix" :repo (str dir) :no-build? false}
              res (ap/apply-each! (partial ap/apply-package! ctx)
                                  [{:name "good" :latest "1.1.0" :apply :pin :hash-mode :url}
                                   {:name "bad" :latest "1.1.0" :apply :pin :hash-mode :url}]
                                  nil)
              final-pins (pins/read-pins pf)]
          (is (= ["good"] (mapv :name (:updated res))))
          (is (= ["bad"] (mapv #(get-in % [:item :name]) (:failed res))))
          (is (= "1.1.0" (:version (first (filter #(= "good" (:name %)) (:packages final-pins))))))
          (is (= "1.0.0" (:version (first (filter #(= "bad" (:name %)) (:packages final-pins)))))
              "failed package rolled back while successful sibling stayed")))
      (finally (fs/delete-tree dir)))))

(deftest apply-survives-a-real-heap-oom-in-one-item
  (let [dir (fs/create-temp-dir {:prefix "updates-oom-test-"})
        script (str (fs/path dir "run.clj"))
        prog (pr-str
              '(let [[dir] *command-line-args*
                     pf (str dir "/pins.lock")
                     guix (str dir "/guix")
                     initial (updates.pins/render-pins
                              {:packages [{:kind :package :name "big" :version "1.0.0"
                                           :hash (apply str (repeat 52 "1")) :apply :pin :hash-mode :source
                                           :rebuild ["home"] :check {:type :github-release :repo "o/big" :prefix "v"}}]
                               :overrides [] :vendored []})]
                 (spit pf initial)
                 (spit (str dir "/channels.scm") "(list)")
                 (spit guix "#!/bin/sh\ncase \"$*\" in *build*) head -c 400000000 /dev/zero >&2;; esac\nexit 1\n")
                 (babashka.fs/set-posix-file-permissions guix "rwx------")
                 (let [ctx {:pins-file pf :guix guix :repo dir :channels-file (str dir "/channels.scm")
                            :builder-flags (constantly []) :no-build? true}
                       res (updates.apply/apply-each!
                            (fn [item] (if (= "big" (:name item)) (updates.apply/apply-package! ctx item) {:status :updated}))
                            [{:name "big" :latest "2.0.0" :apply :pin :hash-mode :source} {:name "small" :latest "2.0.0"}]
                            nil)]
                   (prn {:updated (mapv :name (:updated res))
                         :failed (mapv (comp :name :item) (:failed res))
                         :pins-restored (= initial (slurp pf))}))))]
    (try
      (spit script (str "(require 'babashka.fs 'updates.apply 'updates.pins)\n" prog))
      (let [{:keys [exit out err]}
            (p/shell {:continue true :out :string :err :string :extra-env {"FBB_HEAP_MB" "160"}}
                     "snabb" "-cp" (str repo "/desktop/lib") script (str dir))]
        (is (zero? exit) (str "an OOM in one item must not abort the run: " (check/last-line err)))
        (is (= {:updated ["small"] :failed ["big"] :pins-restored true}
               (read-string (or (last (str/split-lines (str/trim out))) "nil")))))
      (finally (fs/delete-tree dir)))))

(deftest vendored-merge-refuses-to-advance-commit-on-conflict
  (let [dir (fs/create-temp-dir {:prefix "updates-vendored-test-"})
        upstream-git (str (fs/path dir "upstream.git"))
        local-repo (str (fs/path dir "repo"))
        pf (str (fs/path local-repo "pins.lock"))
        local-sub (str (fs/path local-repo "desktop/sub"))
        git (fn [& args] (str/trim (:out (apply p/shell {:dir upstream-git :out :string :err :string} "git" args))))]
    (try
      (fs/create-dirs upstream-git)
      (fs/create-dirs local-sub)
      (git "init" "-q")
      (git "config" "user.email" "test@example.com")
      (git "config" "user.name" "Test")
      (spit (str upstream-git "/a.txt") "line1\nline2\n")
      (git "add" "a.txt")
      (git "commit" "-q" "-m" "base")
      (let [c1 (git "rev-parse" "HEAD")]
        (spit (str upstream-git "/a.txt") "line1\nupstream-change\n")
        (git "add" "a.txt")
        (git "commit" "-q" "-m" "upstream")
        (let [c2 (git "rev-parse" "HEAD")]
          (spit (str local-sub "/a.txt") "line1\nlocal-change\n")
          (pins/write-pins! pf {:packages [] :overrides []
                                :vendored [{:kind :vendored :dir "sub" :name "sub"
                                            :repo "o/r" :commit c1 :apply :merge}]})
          (with-redefs [check/checkout! (fn [_ _] upstream-git)] ; test-hygiene: ok, point remote checkout boundary at local temp git repo
            (let [res (ap/apply-vendored! {:home (str dir) :repo local-repo :pins-file pf}
                                          {:name "sub" :dir "sub" :repo "o/r"
                                           :current c1 :latest c2 :apply :merge})]
              (is (= :conflict (:status res)))
              (is (= ["desktop/sub/a.txt"] (:conflicts res)))
              (is (= c1 (:commit (first (:vendored (pins/read-pins pf)))))
                  "commit MUST NOT advance when conflicts exist"))
            (spit (str local-sub "/a.txt") "line1\nline2\n")
            (let [res2 (ap/apply-vendored! {:home (str dir) :repo local-repo :pins-file pf}
                                           {:name "sub" :dir "sub" :repo "o/r"
                                            :current c1 :latest c2 :apply :merge})]
              (is (= :updated (:status res2)))
              (is (= c2 (:commit (first (:vendored (pins/read-pins pf))))))
              (is (= "line1\nupstream-change\n" (slurp (str local-sub "/a.txt"))))))))
      (finally (fs/delete-tree dir)))))

(deftest flatpak-outdated-means-remote-commit-differs-from-deployed-commit
  (let [installed [{:source "flatpak" :name "com.google.Chrome" :current "159.0.58-1"
                    :build "fd806c87aaff" :origin "flathub" :ref "app/com.google.Chrome/aarch64/stable"
                    :installation "system"}
                   {:source "flatpak" :name "org.idea" :current "2026.3.2"
                    :build "b8fadcd5b19d" :origin "flathub" :ref "app/org.idea/aarch64/stable"
                    :installation "system"}
                   {:source "flatpak" :name "gone.App" :current "1" :build "aaaaaaaaaaaa"
                    :origin "flathub" :ref "app/gone.App/aarch64/stable" :installation "system"}]
        remote {"app/com.google.Chrome/aarch64/stable" {:commit "3bc5a36eb32d116cd86f" :version ""}
                "app/org.idea/aarch64/stable" {:commit "b8fadcd5b19d" :version "2026.3.2"}}
        [chrome idea gone] (check/flatpak-compare installed remote)]
    (is (cli/outdated? chrome) "new commit with unknown version is an update")
    (is (= "159.0.58-1 (3bc5a36eb32d)" (cli/display-latest chrome)))
    (is (= "https://flathub.org/apps/com.google.Chrome" (:changelog chrome)))
    (is (not (cli/outdated? idea)) "same commit is current")
    (is (= "=" (cli/display-latest idea)))
    (is (re-find #"not found on remote flathub" (:error gone)))))

(deftest flatpak-check-isolates-failures-per-installation-and-remote
  (let [items [{:name "a" :ref "app/a" :build "111111111111" :origin "flathub" :installation "system"}
               {:name "b" :ref "app/b" :build "222222222222" :origin "other" :installation "system"}
               {:name "c" :ref "app/c" :build "333333333333" :origin "flathub" :installation "user"}]
        calls (atom [])]
    (with-redefs [check/flatpak-remote-refs ; test-hygiene: ok, stub external flatpak remote boundary for error isolation
                  (fn [installation remote]
                    (swap! calls conj [installation remote])
                    (if (= "other" remote)
                      (throw (ex-info "Permission denied" {}))
                      {"app/a" {:commit "999999999999"} "app/c" {:commit "333333333333"}}))]
      (let [by-name (into {} (map (juxt :name identity) (check/check-flatpak items)))]
        (is (= #{["system" "flathub"] ["system" "other"] ["user" "flathub"]} (set @calls)))
        (is (cli/outdated? (by-name "a")))
        (is (= "Permission denied" (:error (by-name "b"))))
        (is (not (cli/outdated? (by-name "c"))))))))

(deftest pruned-overrides-leave-the-cached-prune-hint
  (let [pins-data {:overrides [{:name "xxd" :version "9.2"}]}
        items [{:source "channel" :name "guix"
                :prunable [{:name "btop" :override "1.4.8" :guix "1.4.8"}
                           {:name "xxd" :override "9.2" :guix "9.3"}]}
               {:source "package" :name "fd"}]]
    (is (= [["xxd"] nil] (mapv #(some->> (:prunable %) (mapv :name)) (cli/drop-pruned pins-data items))))))

(deftest cli-validates-selectors-aliases-and-plan-filtering
  (is (thrown-with-msg? Exception #"unknown source" (cli/parse-args ["status" "githbu"])))
  (is (thrown-with-msg? Exception #"cannot combine" (cli/parse-args ["--refresh" "--cached"])))
  (is (:help (cli/parse-args ["--help"])))
  (let [parsed (cli/parse-args ["apply" "github/fd" "latest/btop" "upstream/retro" "guix"])]
    (is (= [["package" "fd"] ["override" "btop"] ["vendored" "retro"] ["channel" nil]]
           (mapv (juxt :source :name) (:selectors parsed)))))
  (let [items [{:source "package" :name "fd" :current "1" :latest "2" :apply :pin}
               {:source "package" :name "quint" :current "1" :latest "2" :apply :manual}
               {:source "release" :name "ripgrep" :current "1" :latest "2"}
               {:source "package" :name "broken" :current "1" :latest "2" :error "timeout"}]]
    (is (= ["fd"] (mapv :name (cli/plan-apply items [])))
        "bare apply skips manual, opt-in release, and errored items")
    (is (= ["quint" "ripgrep"]
           (mapv :name (cli/plan-apply items [(cli/normalize-selector "package/quint")
                                              (cli/normalize-selector "release/ripgrep")])))
        "explicit selectors include manual and opt-in items"))
  (let [ctx (cli/make-context repo)
        {:keys [items]} (cli/inventory ctx [(cli/normalize-selector "package/antigravity-cli")
                                            (cli/normalize-selector "package/beatdropd")]
                                       (cache/empty-cache))
        by-name (into {} (map (juxt :name identity) items))]
    (is (re-matches #"\d+\.\d+.*" (:current (by-name "antigravity-cli")))
        "json-manifest package with build still uses version as :current")
    (is (ver/sha? (:current (by-name "beatdropd")))
        "git-head package uses commit SHA as :current")))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
