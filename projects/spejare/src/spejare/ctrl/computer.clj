(ns spejare.ctrl.computer
  (:require [clojure.string :as str]
            [spejare.controls :as controls]
            [spejare.ctrl.protocol :as proto]
            [spejare.perceive :as perceive]
            [spejare.segel :as segel]))

(defn- focused-element [{:keys [elements]}]
  (some #(when (:focused %) %) elements))

(defn windows->controls
  "Fallback numbered control snapshot derived from visible windows when no
  AT-SPI2 extractor is attached yet."
  [{:keys [elements]}]
  (controls/normalize-controls
   (map-indexed
    (fn [i {:keys [label class x y w h hidden]}]
      {:id (inc i)
       :role :window
       :name (if hidden "[hidden]" (or (not-empty label) (not-empty class) (str "window-" (inc i))))
       :row (when (and (not hidden) (not-empty class) (not= label class)) class)
       :rect {:x x :y y :w w :h h}
       :secret (boolean hidden)})
    elements)))

(defrecord ComputerController [socket secrets]
  proto/Controller
  (controller-kind [_] :computer)
  (observe! [_ _]
    (let [obs (proto/mask-private (segel/observe socket secrets))
          focused (focused-element obs)]
      (assoc obs
             :controller :computer
             :state-hash (or (:hash focused) (:hash obs))
             :controls (windows->controls obs))))
  (act! [_ planned action]
    (segel/act! socket planned action))
  (capture! [_ obs region opts]
    (when-not (proto/private-visible? obs region)
      (perceive/capture-frame obs region opts)))
  (focus-window! [_ query]
    (let [q (str/lower-case (str/trim (str query)))
          obs (proto/mask-private (segel/observe socket secrets))
          hit (when (seq q)
                (some #(when (and (not (:hidden %))
                                  (or (str/includes? (str/lower-case (str (:label %))) q)
                                      (str/includes? (str/lower-case (str (:class %))) q)))
                         %)
                      (:elements obs)))]
      (when-let [wid (:window hit)]
        (segel/focus-window! socket wid)
        hit)))
  (close! [_] nil))

(defn make
  [socket secrets]
  (->ComputerController socket secrets))
