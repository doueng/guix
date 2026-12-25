(ns tern.filecolor
  (:require [tern.lscolors :as ls]))

(def palette-faces
  ["comment" "err" "string" "type_" "keyword" "def" "builtin" "text"
   "comment" "err" "string" "type_" "keyword" "def" "builtin" "text"])

(defn- cube [n] (if (zero? n) 0 (+ 55 (* 40 n))))

(defn index-rgb
  [n]
  (if (>= n 232)
    (let [g (+ 8 (* 10 (- n 232)))] (+ (* g 65536) (* g 256) g))
    (let [n (- n 16)] (+ (* 65536 (cube (quot n 36))) (* 256 (cube (mod (quot n 6) 6))) (cube (mod n 6))))))

(defn color
  [code]
  (let [{:keys [fg bold? dim?]} (ls/style code)
        c (cond (int? fg) (palette-faces fg)
                (and (vector? fg) (= :index (first fg))) (let [n (second fg)] (if (< n 16) (palette-faces n) (index-rgb n)))
                (vector? fg) (let [[_ r g b] fg] (+ (* 65536 r) (* 256 g) b))
                dim? "comment"
                bold? "text")]
    (when c [c (boolean bold?)])))

(defn of-file
  ([path name] (of-file (ls/table) path name))
  ([tbl path name]
   (some->> (ls/entry path name) (ls/code tbl) color)))
