(ns spejare.ctrl.protocol
  (:require [clojure.string :as str]))

(defprotocol Controller
  (controller-kind [this] "Keyword identifying controller: :computer, :browser, or :terminal.")
  (observe! [this opts] "Returns redacted observation map with :controller, :state-hash, :elements, and optional :controls.")
  (act! [this planned action] "Executes one hash-bound action. Returns :ok, :stale, or :dropped.")
  (capture! [this obs region opts] "Captures a cropped image when no private window is visible, else nil.")
  (focus-window! [this query] "Focuses a matching window or target directly when supported. Returns truthy on match.")
  (close! [this] "Releases any controller resources."))

(def private-classes
  ["keepass" "keepassxc" "1password" "bitwarden" "pass" "gopass"
   "polkit" "pinentry" "biogate" "greetd"])

(defn- whole-word? [s word]
  (boolean (re-find (re-pattern (str "(?<![\\p{L}\\p{N}])" word "(?![\\p{L}\\p{N}])")) s)))

(defn private-window?
  [{:keys [hidden class label]}]
  (let [c (str/lower-case (str class))
        t (str/lower-case (str label))]
    (boolean (or hidden
                 (some #(or (str/includes? c %) (whole-word? t %)) private-classes)))))

(defn mask-private
  [obs]
  (update obs :elements
          (fn [els]
            (mapv #(if (private-window? %) (assoc % :label "[hidden]" :hidden true) %) els))))

(defn private-visible?
  [{:keys [elements]} region]
  (if-not region
    (boolean (some private-window? elements))
    (let [{:keys [x y w h]} region]
      (boolean (some #(and (private-window? %)
                           (< (:x %) (+ x w)) (< x (+ (:x %) (:w %)))
                           (< (:y %) (+ y h)) (< y (+ (:y %) (:h %))))
                     elements)))))
