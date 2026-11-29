(ns keyway.gens.sequences
  "Generators for keyway.property-test: key sequences in kanata-sim's format
  for `keyway sim`. Agents may rewrite this file (desktop/build/pbt, bb try
  keyway-engine); the properties stay in the test file."
  (:require [clojure.test.check.generators :as gen]))

(def mods ["caps" "lsft" "rsft" "lalt" "ralt" "lmet" "rmet"])
(def letters ["a" "c" "v" "x" "z" "t" "w" "h" "l" "f" "3" "bspc" "left" "spc" "sleep"])
(def rare ["lctl" "esc"])
(def gaps [1 3 10 40 150 199 200 201 250 600])

(def gen-choice
  "[:press key gap], [:release gap] (the index picks a held key), [:app name], [:touch]."
  (gen/frequency
   [[5 (gen/tuple (gen/return :press) (gen/one-of [(gen/elements mods) (gen/elements letters)]) (gen/elements gaps))]
    [1 (gen/tuple (gen/return :press) (gen/elements rare) (gen/elements gaps))]
    [5 (gen/tuple (gen/return :release) gen/nat (gen/elements gaps))]
    [1 (gen/tuple (gen/return :app) (gen/elements ["base" "terminal" "intellij"]))]
    [1 (gen/return [:touch])]]))

(defn events
  "CHOICES as a valid sequence: a key is pressed only when up and released only
  when down, and every key is released at the end."
  [choices]
  (loop [[c & cs] choices down [] acc []]
    (if-not c
      (into acc (concat (mapcat (fn [k] [(str "u:" k) "t:10"]) down) ["t:600"]))
      (case (first c)
        :press (let [[_ k g] c]
                 (if (some #{k} down)
                   (recur cs down acc)
                   (recur cs (conj down k) (conj acc (str "d:" k) (str "t:" g)))))
        :release (if (empty? down)
                   (recur cs down acc)
                   (let [[_ i g] c k (nth down (mod i (count down)))]
                     (recur cs (vec (remove #{k} down)) (conj acc (str "u:" k) (str "t:" g)))))
        :app (recur cs down (conj acc (str "ls:" (second c))))
        :touch (recur cs down (conj acc "tp"))))))

(def gen-input
  "{:events [...]}"
  (gen/fmap (fn [cs] {:events (events cs)}) (gen/vector gen-choice 0 40)))
