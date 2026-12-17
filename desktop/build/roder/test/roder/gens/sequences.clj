(ns roder.gens.sequences
  "Generators for roder.property-test: key sequences in kanata-sim's format
  for `roder sim`. Agents may rewrite this file (desktop/build/pbt, bb try
  roder-engine); the properties stay in the test file."
  (:require [clojure.test.check.generators :as gen]))

(def mods ["caps" "lsft" "rsft" "lalt" "ralt" "lmet" "rmet" "rctl"])
(def letters ["a" "c" "v" "x" "z" "t" "w" "h" "j" "k" "l" "f" "3" "4" "bspc" "left" "right" "spc" "sleep"])
(def rare ["lctl" "esc"])
(def gen-gap
  (gen/frequency [[1 (gen/return 0)]
                  [2 (gen/elements [1 199 200 201 250 600])]
                  [4 (gen/choose 0 600)]]))

(def default-weights {:press 5 :rare 1 :release 5 :app 1 :touch 1})

(defn gen-choice
  "[:press key gap repeat?], [:release gap] (the index picks a held key), [:app
  name], [:touch], drawn with WEIGHTS. REPEAT is the weight of a press that
  repeats a key already down, as key repeat sends."
  [weights repeat]
  (let [rep (gen/frequency [[repeat (gen/return true)] [6 (gen/return false)]])]
    (gen/frequency
     (filter (comp pos? first)
             [[(:press weights) (gen/tuple (gen/return :press) (gen/one-of [(gen/elements mods) (gen/elements letters)]) gen-gap rep)]
              [(:rare weights) (gen/tuple (gen/return :press) (gen/elements rare) gen-gap rep)]
              [(:release weights) (gen/tuple (gen/return :release) gen/nat gen-gap)]
              [(:app weights) (gen/tuple (gen/return :app) (gen/elements ["base" "terminal" "intellij"]))]
              [(:touch weights) (gen/return [:touch])]]))))

(defn events
  "CHOICES as a sequence a keyboard can send: a key is released only when
  down, pressed again while down only as key repeat (a press with repeat?
  set), and every key is released at the end."
  [choices]
  (loop [[c & cs] choices down [] acc []]
    (if-not c
      (into acc (concat (mapcat (fn [k] [(str "u:" k) "t:10"]) down) ["t:600"]))
      (case (first c)
        :press (let [[_ k g repeat?] c]
                 (if (some #{k} down)
                   (recur cs down (cond-> acc repeat? (conj (str "d:" k) (str "t:" g))))
                   (recur cs (conj down k) (conj acc (str "d:" k) (str "t:" g)))))
        :release (if (empty? down)
                   (recur cs down acc)
                   (let [[_ i g] c k (nth down (mod i (count down)))]
                     (recur cs (vec (remove #{k} down)) (conj acc (str "u:" k) (str "t:" g)))))
        :app (recur cs down (conj acc (str "ls:" (second c))))
        :touch (recur cs down (conj acc "tp"))))))

(def gen-input
  "{:events [...]}. Each case draws its own policy: the default weights or a
  random weight (0 to 6) per kind of choice, so some cases press and never
  release until the end, or only switch apps and tap; how often a held key
  repeats; and a length that is short in most cases and long in some."
  (gen/let [weights (gen/one-of [(gen/return default-weights)
                                 (gen/fmap #(zipmap (keys default-weights) %) (gen/vector (gen/choose 0 6) (count default-weights)))])
            repeat (gen/elements [0 0 1 4])
            n (gen/frequency [[4 (gen/return 40)] [1 (gen/return 200)]])]
    (gen/fmap (fn [cs] {:events (events cs)})
              (if (some pos? (vals weights)) (gen/vector (gen-choice weights repeat) 0 n) (gen/return [])))))
