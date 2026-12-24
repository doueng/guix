(ns checks.test-hygiene
  "lint step test-hygiene: text patterns that made this repo's tests flake.
  A rule with :excusable accepts a `; test-hygiene: ok, <reason>` on its line or
  the line above; the others have no good reason."
  (:require [clojure.string :as str]))

(def ok-marker #";\s*test-hygiene:\s*ok,\s*\S+")

;; These two files spell the patterns out.
(defn- own-file? [f] (re-find #"^desktop/build/checks/test[-_]hygiene" f))

(defn test-file? [f]
  (and (re-find #"\.(bb|clj|cljs)$" f)
       (not (own-file? f))
       (or (re-find #"[-_]test\.(bb|clj|cljs)$" f)
           (re-find #"/test\.(bb|clj|cljs)$" f)
           (re-find #"(^|/)test/" f))))

(defn harness-file?
  "E2E scripts, Bombadil harnesses, and headless compositor scenarios."
  [f]
  (and (not (own-file? f))
       (boolean (re-find #"(?:[-_](?:e2e|tty)\.bb|_scenario\.clj)$" f))))

(defn test-or-harness-file? [f]
  (or (test-file? f) (harness-file? f)))

(defn build-file?
  "Tests, e2e scripts and runners: the end-to-end ones are not named *test*."
  [f]
  (and (re-find #"^desktop/build/.*\.(bb|clj|mjs|js)$" f)
       (not (own-file? f))
       (not (re-find #"/(vendor|node_modules)/" f))))

(def rules
  [{:rx #"\((?:clojure\.core/)?with-redefs(?:-fn)?\b" :files test-or-harness-file? :excusable true
    :why "with-redefs in test; prefer real boundaries/DST/PBT (or justify: ; test-hygiene: ok, <reason>)"}
   {:rx #"\((?:java\.lang\.)?Thread/sleep\b" :files test-file? :excusable true
    :why "Thread/sleep in test; prefer virtual clocks/readiness polls (or justify: ; test-hygiene: ok, <reason>)"}
   ;; Each hand-written poll picked its own bound, and a loaded laptop outlasted the short ones.
   {:rx #"\(Thread/sleep\b[^\n]*\n?[^\n]*\(recur\b" :files test-file?
    :why "hand-written poll in test; use test-env/eventually, whose one bound outlasts a loaded laptop"}
   {:rx #"(?i)\bport\b[^\n]{0,80}(?:\(rand-int\b|Math\.random\b)" :files build-file?
    :why "guessed port, which another Worker's run can hold; use free-port of desktop/lib/test_env.clj or test-env.mjs"}
   {:rx #"(?:~|/home/[^/]+|/)/projects/virke\b" :files build-file?
    :why "reads an external live virke checkout, so another Worker's commit there fails this repo's check; use checkouts/link-pinned! or in-repo projects/virke"}])

(defn- comment-line? [line] (boolean (re-find #"^\s*(;|//)" line)))

(defn- hits-at
  "The rules of F whose match starts on line I of LINES."
  [f lines i]
  (let [line (nth lines i "") text (str line "\n" (nth lines (inc i) ""))]
    (when-not (comment-line? line)
      (filter (fn [{:keys [rx files]}]
                (let [m (re-matcher rx text)]
                  (and (files f) (.find m) (<= (.start m) (count line)))))
              rules))))

(defn problems
  "[line-number why] for each problem in file F with TEXT, stale ok markers
  included: an opt-out that outlived its call would hide the next one put there."
  [f text]
  (let [lines (str/split-lines text)
        ok? (fn [i] (boolean (re-find ok-marker (nth lines i ""))))]
    (concat
     (for [i (range (count lines))
           {:keys [why excusable]} (hits-at f lines i)
           :when (not (and excusable (or (ok? i) (and (pos? i) (ok? (dec i))))))]
       [(inc i) why])
     (for [i (range (count lines))
           :when (and (test-file? f) (ok? i)
                      (not-any? :excusable (concat (hits-at f lines i) (hits-at f lines (inc i)))))]
       [(inc i) "test-hygiene ok marker excuses nothing on its line or the next; remove it"]))))
