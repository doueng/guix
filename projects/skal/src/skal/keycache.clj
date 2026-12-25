(ns skal.keycache
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [skal.state :as st]))

(defn- cache-file []
  (io/file (or (not-empty (get @st/env "XDG_CACHE_HOME")) (str (st/home) "/.cache")) "skal" "keymap.edn"))

(defn- user-file []
  (io/file (or (not-empty (get @st/env "XDG_CONFIG_HOME")) (str (st/home) "/.config")) "skal" "keymap.edn"))

(defn- stamp [r] (when r (let [f (io/file r)] [(str r) (.lastModified f) (.length f)])))

(defn cache-key []
  (let [u (user-file)]
    (hash [(stamp (io/resource "skal/keymap.edn")) (stamp (io/resource "skal/keys.clj"))
           (stamp (io/resource "skal/keymap.clj")) (when (.exists u) (slurp u))])))

(defn prepared
  []
  (let [k (cache-key)
        f (cache-file)
        hit (when (.exists f) (try (let [c (edn/read-string (slurp f))] (when (= k (:key c)) (:prepared c)))
                                   (catch Exception _ nil)))]
    (or hit
        (let [p ((requiring-resolve 'skal.keymap/prepare))]
          (when (empty? (:problems p))
            (try (io/make-parents f) (spit f (pr-str {:key k :prepared p})) (catch Exception _ nil)))
          p))))
