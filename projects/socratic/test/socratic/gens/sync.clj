(ns socratic.gens.sync
  "Generators for sync properties: varied cards across all vocab/card-kinds,
  per-trial immutable log tables allowing :at ties, structural bad cards and
  bad logs (including non-map JSON values), and flaky-network histories."
  (:require [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [socratic.vocab :as vocab]))

(def card-ids ["c-a" "c-b" "c-c" "c-d"])
(def subjects ["julius-caesar" "laptop"])
(def all-card-kinds (vec (sort vocab/card-kinds)))

(defn gen-good-card?
  "Independent generator-level oracle: valid generated cards have id starting c-."
  [c]
  (and (map? c) (string? (:id c)) (str/starts-with? (:id c) "c-")))

(defn gen-good-log?
  "Independent generator-level oracle: valid generated logs have id starting l-."
  [l]
  (and (map? l) (string? (:id l)) (str/starts-with? (:id l) "l-")))

(def gen-card
  (gen/let [id (gen/elements card-ids)
            subject (gen/elements subjects)
            kind (gen/elements all-card-kinds)
            front (gen/elements ["Q1" "Q2" "Q3" "Why?"])
            back (gen/elements ["A1" "A2" "Because."])
            refs (gen/elements [nil [] ["1.1.1"] ["3.2.82-96" "1.2.135"]])
            origin (gen/elements [nil {:session "s1"} {:starter "laptop"}])
            created-at (gen/choose 1 4)
            updated-at (gen/choose 1 6)
            suspended gen/boolean
            deleted gen/boolean]
    {:id id :subject subject :kind kind :front front :back back :refs refs :origin origin
     :created-at created-at :updated-at updated-at :suspended suspended :deleted deleted}))

(def gen-bad-card
  "Structurally invalid cards: non-map JSON values, unknown kinds, blank
  required fields, bad :refs, non-int timestamps."
  (gen/one-of
   [(gen/elements [nil 123 "bad" [1] true])
    (gen/let [base gen-card
              mutation (gen/elements
                        [#(assoc % :id "")
                         #(assoc % :id "   ")
                         #(assoc % :id nil)
                         #(assoc % :id 42)
                         #(assoc % :id [1 2])
                         #(assoc % :id "bad-kind" :kind "gossip")
                         #(assoc % :id "bad-kind-nil" :kind nil)
                         #(assoc % :id "bad-subj" :subject "")
                         #(assoc % :id "bad-subj-blank" :subject "  ")
                         #(assoc % :id "bad-front" :front "")
                         #(assoc % :id "bad-front-blank" :front " \t ")
                         #(assoc % :id "bad-back" :back "")
                         #(assoc % :id "bad-back-blank" :back "   ")
                         #(assoc % :id "bad-refs-str" :refs "1.1.1")
                         #(assoc % :id "bad-refs-int" :refs 99)
                         #(assoc % :id "bad-refs-elem" :refs [123])
                         #(assoc % :id "bad-refs-mixed" :refs ["1.1.1" nil])
                         #(assoc % :id "bad-created" :created-at "1")
                         #(assoc % :id "bad-updated" :updated-at nil)])]
      (mutation base))]))

(def gen-log-table
  "Per-trial immutable log table: distinct l-* ids, allowing :at ties and varied
  optional fields (:duration-ms, :device)."
  (gen/let [entries (gen/vector
                     (gen/hash-map
                      :card (gen/elements card-ids)
                      :rating (gen/choose 1 4)
                      :at (gen/elements [1000 2000 2000 3000 4000])
                      :duration-ms (gen/elements [nil 0 250 1500])
                      :device (gen/elements [nil "phone" "web"]))
                     1 10)]
    (vec (map-indexed (fn [i e] (assoc e :id (str "l-" (inc i)))) entries))))

(def gen-bad-log
  "Structurally invalid logs: non-maps, out-of-range ratings, non-positive :at,
  blank/missing :id or :card, bad :duration-ms or :device."
  (gen/elements [nil
                 123
                 "bad"
                 [1]
                 {:id "bad-r0" :card "c-a" :rating 0 :at 1000}
                 {:id "bad-r5" :card "c-a" :rating 5 :at 1000}
                 {:id "bad-r7" :card "c-a" :rating 7 :at 1000}
                 {:id "bad-r-nil" :card "c-a" :rating nil :at 1000}
                 {:id "bad-r-str" :card "c-a" :rating "3" :at 1000}
                 {:id "bad-r-flt" :card "c-a" :rating 2.5 :at 1000}
                 {:id "bad-at0" :card "c-a" :rating 3 :at 0}
                 {:id "bad-at-neg" :card "c-a" :rating 3 :at -5}
                 {:id "bad-at-nil" :card "c-a" :rating 3}
                 {:id "bad-at-str" :card "c-a" :rating 3 :at "1000"}
                 {:id "" :card "c-a" :rating 3 :at 1000}
                 {:id "   " :card "c-a" :rating 3 :at 1000}
                 {:id [1] :card "c-a" :rating 3 :at 1000}
                 {:id "bad-card-nil" :card nil :rating 3 :at 1000}
                 {:id "bad-card-blank" :card "  " :rating 3 :at 1000}
                 {:id "bad-dur-neg" :card "c-a" :rating 3 :at 1000 :duration-ms -1}
                 {:id "bad-dur-str" :card "c-a" :rating 3 :at 1000 :duration-ms "500"}
                 {:id "bad-dur-flt" :card "c-a" :rating 3 :at 1000 :duration-ms 1.5}
                 {:id "bad-dev-int" :card "c-a" :rating 3 :at 1000 :device 123}
                 {:id "bad-dev-vec" :card "c-a" :rating 3 :at 1000 :device []}]))

(defn gen-batch-from [log-table]
  (gen/let [cards (gen/vector (gen/frequency [[4 gen-card] [1 gen-bad-card]]) 0 5)
            logs (gen/vector (gen/frequency [[4 (gen/elements log-table)] [1 gen-bad-log]]) 0 6)]
    {:cards cards :logs logs}))

(def gen-batch
  (gen/let [table gen-log-table]
    (gen-batch-from table)))

(def gen-history
  "Batches sharing one per-trial log table, with bounded repeats simulating retries."
  (gen/let [table gen-log-table
            batches (gen/vector (gen-batch-from table) 1 6)
            repeats (gen/vector (gen/choose 0 (dec (count batches))) 0 3)]
    (into batches (map #(nth batches %)) repeats)))

(def gen-history-and-perm
  (gen/let [h gen-history
            perm (gen/shuffle h)]
    [h perm]))
