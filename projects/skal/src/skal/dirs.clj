(ns skal.dirs
  (:require [clojure.string :as str]))

(def ^:private keep-dirs 25)

(defn visit
  [{:keys [cwd back] :as d} to]
  (if (= to cwd)
    d
    (assoc d :cwd to :back (vec (take-last keep-dirs (conj (vec back) cwd))) :fwd [])))

(defn prev
  [{:keys [cwd back fwd]}]
  (when (seq back)
    {:cwd (peek back) :back (pop back) :fwd (conj (vec fwd) cwd)}))

(defn next
  [{:keys [cwd back fwd]}]
  (when (seq fwd)
    {:cwd (peek fwd) :back (conj (vec back) cwd) :fwd (pop fwd)}))

(defn dots
  "The folder .. or ... or more dots climbs to: one level per dot after the
  first; nil when word is not only dots."
  [word]
  (when (re-matches #"\.\.+" word)
    (str/join "/" (repeat (dec (count word)) ".."))))
