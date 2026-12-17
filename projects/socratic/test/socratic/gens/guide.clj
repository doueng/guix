(ns socratic.gens.guide
  "Generators for guide compiler properties: full valid .guide documents
  (prose, questions, indented figures, anchors, starter cards, comments,
  blank lines, Unicode) with pinned expected ASTs, plus an adversarial
  invalid-guide generator covering every syntax and semantic error."
  (:require [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [socratic.vocab :as vocab]))

(def guide-card-kinds (vec (sort (keys (:card-kinds (vocab/of {:kind :guide}))))))

(def gen-word
  (gen/frequency
   [[6 (gen/fmap #(apply str %) (gen/vector gen/char-alpha 1 8))]
    [2 (gen/elements ["café" "naïve" "“quote”" "em—dash" "M1→RAM"])]]))

(def gen-sentence
  (gen/fmap #(str/join " " %) (gen/vector gen-word 1 5)))

(def gen-figure-body
  (gen/let [indent (gen/choose 0 4)
            extra (gen/vector (gen/choose 0 3) 1 4)
            rows (gen/vector gen-sentence (count extra))]
    (let [pad (apply str (repeat indent " "))
          raw-lines (mapv (fn [ex s] (str pad (apply str (repeat ex " ")) s)) extra rows)
          min-ind (apply min (map #(count (re-find #"^ *" %)) raw-lines))
          expected (str/trim (str/join "\n" (map #(str/trimr (subs % min-ind)) raw-lines)))]
      {:raw raw-lines :expected expected})))

(def gen-line-item
  (gen/frequency
   [[4 (gen/let [s gen-sentence anchor? gen/boolean]
         {:kind :prose :text s :anchor? anchor?})]
    [3 (gen/let [s gen-sentence anchor? gen/boolean]
         {:kind :question :text s :anchor? anchor?})]
    [2 (gen/let [fig gen-figure-body anchor? gen/boolean]
         {:kind :figure :raw (:raw fig) :text (:expected fig) :anchor? anchor?})]]))

(def gen-valid-guide
  "Generates a valid .guide document with full syntax and pinned expected
  parts, units, lines, and cards."
  (gen/let [chapters (gen/vector
                      (gen/let [title gen-sentence
                                sections (gen/vector
                                          (gen/let [stitle gen-sentence
                                                    items (gen/vector gen-line-item 1 5)
                                                    comment? gen/boolean
                                                    blank? gen/boolean]
                                            {:title stitle :items items :comment? comment? :blank? blank?})
                                          1 3)]
                        {:title title :sections sections})
                      1 3)
            card-specs (gen/vector
                        (gen/hash-map
                         :kind (gen/elements guide-card-kinds)
                         :mode (gen/elements [:empty :single :same-range :forward-range])
                         :idx-a gen/nat
                         :idx-b gen/nat
                         :front gen-sentence
                         :back gen-sentence)
                        0 6)]
    (let [;; Assign refs and unique anchor names deterministically across chapters/sections.
          {:keys [src-lines exp-parts exp-units exp-lines anchors]}
          (loop [[ch & more-ch] (map-indexed vector chapters)
                 acc {:src-lines [] :exp-parts [] :exp-units [] :exp-lines [] :anchors [] :a-seq 0}]
            (if-not ch
              acc
              (let [[ci {:keys [title sections]}] ch
                    p (inc ci)
                    acc (-> acc
                            (update :src-lines conj (str "# " title))
                            (update :exp-parts conj {:n p :title title}))]
                (recur
                 more-ch
                 (reduce
                  (fn [a [si {:keys [title items comment? blank?]}]]
                    (let [u (inc si)
                          a (cond-> (update a :src-lines conj (str "## " title))
                              comment? (update :src-lines conj ";; a guide comment")
                              blank? (update :src-lines conj ""))
                          [a sec-lines]
                          (reduce
                           (fn [[a sls] [li item]]
                             (let [ln (inc li)
                                   ref (str p "." u "." ln)
                                   aname (when (:anchor? item) (str "a" (inc (:a-seq a))))
                                   a (if aname (update a :a-seq inc) a)
                                   line-map {:ref ref :act p :scene u :n ln :speaker nil
                                             :kind (:kind item) :text (:text item)}
                                   emitted (case (:kind item)
                                             :prose [(str (:text item) (when aname (str " {#" aname "}")))]
                                             :question [(str "? " (:text item) (when aname (str " {#" aname "}")))]
                                             :figure (into [(str "@figure" (when aname (str " {#" aname "}")))]
                                                           (conj (:raw item) "@end")))]
                               [(cond-> (-> a
                                            (update :src-lines into emitted)
                                            (update :exp-lines conj line-map))
                                  aname (update :anchors conj {:name aname :ref ref :pos (count (:exp-lines a))}))
                                (conj sls line-map)]))
                           [a []]
                           (map-indexed vector items))]
                      (update a :exp-units conj
                              {:act p :scene u :title title
                               :first (:ref (first sec-lines))
                               :last (:ref (last sec-lines))
                               :lines (count sec-lines)})))
                  acc
                  (map-indexed vector sections))))))
          ;; Build valid starter cards from the anchors that exist (guaranteed <= 80 lines apart).
          n-anch (count anchors)
          {:keys [card-lines card-modes]}
          (reduce
           (fn [acc {:keys [kind mode idx-a idx-b front back]}]
             (let [actual-mode (if (zero? n-anch) :empty mode)
                   [ref-expr chosen-mode]
                   (case actual-mode
                     :empty ["" :empty]
                     :single [(:name (nth anchors (mod idx-a n-anch))) :single]
                     :same-range (let [nm (:name (nth anchors (mod idx-a n-anch)))]
                                   [(str nm ".." nm) :same-range])
                     :forward-range
                     (let [i (mod idx-a n-anch)
                           j (mod idx-b n-anch)
                           [lo hi] (if (<= i j) [i j] [j i])
                           a1 (nth anchors lo)
                           a2 (nth anchors hi)]
                       (if (= lo hi)
                         [(str (:name a1) ".." (:name a1)) :same-range]
                         (let [same-sec? (= (take 2 (str/split (:ref a1) #"\."))
                                            (take 2 (str/split (:ref a2) #"\.")))]
                           [(str (:name a1) ".." (:name a2))
                            (if same-sec? :range-same-section :range-cross-section)]))))]
               (-> acc
                   (update :card-lines conj (str "+ " kind " [" ref-expr "] " front " => " back))
                   (update :card-modes conj chosen-mode))))
           {:card-lines [] :card-modes #{}}
           card-specs)
          text (str/join "\n" (concat src-lines card-lines))]
      {:text text
       :meta {:id "g" :title "Generated Guide"}
       :expected-parts exp-parts
       :expected-units exp-units
       :expected-lines exp-lines
       :card-modes card-modes
       :has-comment? (boolean (some #(= ";; a guide comment" %) src-lines))
       :has-anchored-figure? (boolean (some #(str/starts-with? % "@figure {#") src-lines))})))

(def gen-invalid-guide
  "Injects every syntax and semantic error class that compile-guide must reject
  with clojure.lang.ExceptionInfo."
  (gen/one-of
   [(gen/return {:kind :line-before-section :text "Orphan prose"})
    (gen/return {:kind :line-before-section :text "# C\nOrphan in chapter"})
    (gen/return {:kind :section-before-chapter :text "## Orphan section\nHello"})
    (gen/return {:kind :dup-anchor :text "# C\n## S\nOne {#a}\nTwo {#a}"})
    (gen/return {:kind :missing-anchor :text "# C\n## S\nOne {#a}\n+ fact [missing] Q => A"})
    (gen/return {:kind :backwards-range :text "# C\n## S\nOne {#a}\nTwo {#b}\n+ fact [b..a] Q => A"})
    (gen/let [extra (gen/choose 81 95)]
      {:kind :over-80-range
       :text (str "# C\n## S\nLine 1 {#start}\n"
                  (str/join "\n" (map #(str "Line " %) (range 2 extra)))
                  "\nLast {#end}\n+ fact [start..end] Q => A")})
    (gen/elements
     [{:kind :malformed-range :text "# C\n## S\nOne {#a}\nTwo {#b}\n+ fact [a..] Q => A"}
      {:kind :malformed-range :text "# C\n## S\nOne {#a}\nTwo {#b}\n+ fact [..b] Q => A"}
      {:kind :malformed-range :text "# C\n## S\nOne {#a}\nTwo {#b}\nThree {#c}\n+ fact [a..b..c] Q => A"}])
    (gen/elements
     [{:kind :bad-kind :text "# C\n## S\nOne {#a}\n+ quote [a] Q => A"}
      {:kind :bad-kind :text "# C\n## S\nOne {#a}\n+ gossip [a] Q => A"}])
    (gen/elements
     [{:kind :blank-front-back :text "# C\n## S\nOne {#a}\n+ fact [a]   => A"}
      {:kind :blank-front-back :text "# C\n## S\nOne {#a}\n+ fact [a] Q =>   "}
      {:kind :malformed-card :text "# C\n## S\nOne {#a}\n+ not a card"}])
    (gen/elements
     [{:kind :blank-heading :text "#\n## S\nOne"}
      {:kind :blank-heading :text "#   \n## S\nOne"}
      {:kind :blank-heading :text "# C\n##\nOne"}
      {:kind :blank-heading :text "# C\n##   \nOne"}
      {:kind :blank-heading :text "# C\n## S\n?"}
      {:kind :blank-heading :text "# C\n## S\n?   "}
      {:kind :blank-heading :text "# C\n## S\n+"}])
    (gen/return {:kind :unclosed-figure :text "# C\n## S\n@figure\n  box"})
    (gen/return {:kind :bad-figure-header :text "# C\n## S\n@figure bogus\n  box\n@end"})
    (gen/return {:kind :empty-section :text "# C\n## S\nOne\n## Empty"})]))
