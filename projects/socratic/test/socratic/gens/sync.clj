(ns socratic.gens.sync
  "Generators for the sync property: batches of card edits and review logs as
  phones send them, with retries, duplicates, stale edits and bad rows."
  (:require [clojure.test.check.generators :as gen]))

(def card-ids ["a" "b" "c"])

(def gen-card
  (gen/let [id (gen/elements card-ids)
            t (gen/choose 1 6)
            front (gen/elements ["Q1" "Q2" "Q3"])
            deleted gen/boolean]
    {:id id :subject "julius-caesar" :kind "manual" :front front :back "A" :refs []
     :created-at 1 :updated-at t :suspended false :deleted deleted}))

(def gen-log
  "A log is an immutable fact: one id always has the same content."
  (gen/let [n (gen/choose 1 8)]
    {:id (str "log-" n) :card (nth card-ids (mod n 3)) :rating (inc (mod n 4)) :at (* 1000 n)}))

(def gen-bad
  "Rows a phone must never get stored, at and around each field's limits:
  ratings 0 and 5 just outside 1 to 4, a time of 0 and below, missing fields."
  (gen/elements [{:id "bad-1" :card "a" :rating 7 :at 1000}
                 {:id "bad-2" :card "a" :rating 3 :at -5}
                 {:id "bad-3" :card "a" :rating 0 :at 1000}
                 {:id "bad-4" :card "a" :rating 5 :at 1000}
                 {:id "bad-5" :card "a" :rating 3 :at 0}
                 {:id "bad-6" :card nil :rating 3 :at 1000}
                 {:id "bad-7" :card "a" :rating nil :at 1000}
                 {:id "bad-8" :card "a" :rating 3}]))

(def gen-batch
  (gen/let [cards (gen/vector gen-card 0 4)
            logs (gen/vector (gen/frequency [[9 gen-log] [1 gen-bad]]) 0 5)]
    {:cards cards :logs logs}))

(def gen-history
  "Batches, some sent twice, as a flaky network does."
  (gen/let [batches (gen/vector gen-batch 1 6)
            repeats (gen/vector (gen/choose 0 5) 0 3)]
    (into batches (keep #(get batches %)) repeats)))
