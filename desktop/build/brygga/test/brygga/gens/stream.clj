(ns brygga.gens.stream
  (:require [clojure.test.check.generators :as gen]))

(def gen-char
  (gen/frequency [[6 (gen/elements (seq "abc xyz\r\n"))]
                  [4 (gen/elements (seq "\u001b_rex1;\\0123456789"))]
                  [1 (gen/fmap char (gen/choose 128 255))]]))

(def gen-vt
  (gen/one-of [(gen/fmap #(vector :vt (apply str %)) (gen/vector gen-char 0 12))
               (gen/fmap (fn [[t k]] [:vt-partial t k]) (gen/tuple (gen/fmap #(apply str %) (gen/vector gen-char 0 4)) (gen/choose 1 12)))]))

(def gen-msg
  (gen/one-of [(gen/fmap (fn [[c r]] [:resize c r]) (gen/tuple (gen/choose 1 300) (gen/choose 1 100)))
               (gen/fmap #(vector :msg %) (gen/elements ["title" "bell" "exit" "é ✓"]))]))

(def gen-forged
  (gen/tuple (gen/return :forged) (gen/elements [:longer :shorter :other]) (gen/elements ["title" "exit" "é"])))

(def gen-input
  (gen/hash-map :nonce (gen/fmap str (gen/choose 0 99999))
                :items (gen/vector (gen/frequency [[3 gen-vt] [2 gen-msg] [1 gen-forged]]) 0 14)
                :cuts (gen/vector (gen/choose 0 400) 0 12)))
