#!/usr/bin/env snabb
;; lint step test-hygiene: over generated files, each planted flake pattern is
;; reported on its line, by its rule and nowhere else, whatever stands around it;
;; an ok marker excuses only the rules that allow one, and a marker that excuses
;; nothing is itself reported.
(require '[babashka.fs :as fs] '[clojure.string :as str]
         '[clojure.test :refer [deftest is run-tests]]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])
(load-file (str (fs/parent (fs/absolutize *file*)) "/test_hygiene.clj"))
(alias 'th 'checks.test-hygiene)

(def seed (or (some-> (System/getenv "PBT_SEED") parse-long) (System/currentTimeMillis)))
(def trials (or (some-> (System/getenv "PBT_TRIALS") parse-long) 300))
(def reached (atom #{}))

;; Each block: its lines, and the word its rule's message holds, by the file kinds the rule covers.
(def blocks
  {:sleep {:lines ["(Thread/sleep 50)"] :in {:test ["Thread/sleep in test"] :e2e [] :tty [] :scenario []} :excusable true}
   :redefs {:lines ["(with-redefs [f g] (h))"] :in {:test ["with-redefs"] :e2e ["with-redefs"] :tty ["with-redefs"] :scenario ["with-redefs"]} :excusable true}
   :poll-1 {:lines ["(loop [] (when-not (f) (Thread/sleep 50) (recur)))"]
            :in {:test ["Thread/sleep in test" "hand-written poll"] :e2e [] :tty [] :scenario []} :excusable true}
   :poll-2 {:lines ["(loop [n 0] (when-not (f) (Thread/sleep 50)" "  (recur (inc n))))"]
            :in {:test ["Thread/sleep in test" "hand-written poll"] :e2e [] :tty [] :scenario []} :excusable true}
   :port {:lines ["(def port (+ 20000 (rand-int 1000)))"] :in {:test ["guessed port"] :e2e ["guessed port"] :tty ["guessed port"] :scenario ["guessed port"]}}
   :port-js {:lines ["const PORT = 9200 + Math.floor(Math.random() * 600);"] :in {:test ["guessed port"] :e2e ["guessed port"] :tty ["guessed port"] :scenario ["guessed port"]}}
   :virke {:lines ["(str home \"/projects/virke\")"] :in {:test ["live virke"] :e2e ["live virke"] :tty ["live virke"] :scenario ["live virke"]}}
   :clean {:lines ["(te/eventually #(f))"] :in {:test [] :e2e [] :tty [] :scenario []}}
   :clean-rand {:lines ["(def seed (rand-int 1000))"] :in {:test [] :e2e [] :tty [] :scenario []}}
   :clean-port {:lines ["(def port (te/free-port))"] :in {:test [] :e2e [] :tty [] :scenario []}}})

(def marker " ; test-hygiene: ok, because")

(def block-gen
  (gen/let [kind (gen/elements (sort (keys blocks)))
            form (gen/elements [:code :code :marked :marked-above :commented])]
    {:kind kind :form form}))

(defn render
  "The block's lines, and [line offset, message word] for each expected report."
  [where {:keys [kind form]}]
  (let [{:keys [lines in excusable]} (blocks kind) words (in where)
        excused? #(re-find #"Thread/sleep in test|with-redefs" %)
        left (if (and excusable (seq (filter excused? words))) (remove excused? words) words)
        stale (when (and (= where :test) (not excusable)) [[0 "excuses nothing"]])
        at (fn [n ws] (map #(vector n %) ws))]
    (case form
      :code [lines (at 0 words)]
      :commented [(mapv #(str ";; " %) lines) []]
      :marked [(update lines 0 str marker) (concat stale (at 0 left))]
      :marked-above [(into [(str/triml marker)] lines) (concat stale (at 1 left))])))

(deftest each-planted-pattern-is-reported-where-it-stands
  (let [r (tc/quick-check trials
            (prop/for-all [where (gen/elements [:test :e2e :tty :scenario])
                           bs (gen/vector block-gen 1 8)]
              (let [f (case where
                        :test "desktop/build/x/test.bb"
                        :e2e "desktop/build/x/y-e2e.bb"
                        :tty "desktop/build/x/y-tty.bb"
                        :scenario "desktop/build/x/y_scenario.clj")
                    ;; A blank line apart, so a marker or a recur never reaches the next block.
                    [lines want] (reduce (fn [[ls want] b]
                                           (swap! reached conj [where (:kind b) (:form b)])
                                           (let [[l reports] (render where b)]
                                             [(-> ls (into l) (conj "")) (into want (map (fn [[n w]] [(+ 1 (count ls) n) w]) reports))]))
                                         [[] []] bs)
                    got (th/problems f (str/join "\n" lines))]
                (and (= (sort (map first want)) (sort (map first got)))
                     (every? (fn [[n w]] (some (fn [[m why]] (and (= n m) (str/includes? why w))) got)) want))))
            :seed seed)]
    (when-not (:pass? r) (println "test-hygiene seed" seed (pr-str (:shrunk r))))
    (is (:pass? r))
    (is (= (* 4 4 (count blocks)) (count @reached)) "every pattern was planted in every form and kind of file")))

(println "test-hygiene PBT seed" seed)
(let [{:keys [fail error]} (run-tests)] (System/exit (if (pos? (+ fail error)) 1 0)))
