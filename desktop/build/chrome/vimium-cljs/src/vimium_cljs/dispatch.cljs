;; Google Docs (1px iframe) and Sheets (-9998px editor) keep a hidden contenteditable focused.
;; Mode-over-catcher follows SheetKeys (https://github.com/philc/sheetkeys, MIT, Copyright (c) Phil Crosby).
(ns vimium-cljs.dispatch
  (:require [clojure.string :as str]
            [vimium-cljs.keys :as keys]))

(def initial {:mode :normal :keys keys/initial :suspended false})

(def ^:private text-keys #{"Enter" "Backspace" "Delete" "Tab"})

(defn edits-text? [{:keys [key ctrl alt meta]}]
  (boolean (and (string? key) (not (or ctrl alt meta))
                (or (= 1 (count key)) (text-keys key)))))

(def ^:private resume-commands #{"focusInput"})

(def ^:private own-handlers #{:hints :visual :marks-create :marks-goto :focus-input})

(def consumes #{:swallow :suspend :resume :blur :pending :reset :command :exit})

(defn- normal [st] (assoc st :mode :normal :keys keys/initial))

(defn decide
  [{:keys [trie pass-keys enabled] :or {pass-keys "" enabled true}} {:keys [mode suspended] :as st} focus {:keys [ks esc? text?]}]
  (let [suspended (and suspended (= focus :catcher))
        st (if (= focus :catcher) st (assoc st :suspended false))]
    (cond
      (and esc? (not= mode :normal)) {:state (cond-> (normal st) (= focus :catcher) (assoc :suspended true))
                                      :effect [:exit mode]}
      (own-handlers mode) {:state st :effect [:handler mode]}
      (= :find mode) {:state st :effect [:pass]}
      (nil? ks) {:state st :effect [:pass]}
      (not enabled) {:state (normal st) :effect [:pass]}

      (and (= focus :field) esc?) {:state (normal st) :effect [:blur]}
      (= focus :field) {:state st :effect [:type]}
      (and (= focus :app-field) esc?) {:state (normal st) :effect [:pass]}
      (= focus :app-field) {:state st :effect [:type]}
      (and (= focus :catcher) (not suspended) esc?) {:state (assoc (normal st) :suspended true) :effect [:suspend]}
      (and (= focus :catcher) (not suspended)) {:state st :effect [:type]}

      :else
      (let [{ks-state :state :keys [result] :as r} (keys/step trie (:keys st) ks esc? pass-keys)
            st (assoc st :keys ks-state)]
        (case result
          :command (if (and suspended (resume-commands (get-in r [:command :command])))
                     {:state (assoc st :suspended false) :effect [:resume]}
                     {:state st :effect [:command (:command r) (:count r)]})
          :pending {:state st :effect [:pending]}
          :reset {:state st :effect [:reset]}
          :pass (cond esc? {:state st :effect [:escape]}
                      (and suspended text? (not (keys/pass-key-match? pass-keys ks)))
                      {:state st :effect [:swallow]}
                      :else {:state st :effect [:pass]}))))))

(defn indicator [{:keys [mode line suspended focus hints? enabled] :or {enabled true}}]
  (cond (not enabled) "off"
        hints? "hints"
        :else (case mode
                :hints "hints"
                :visual (if line "visual-line" "visual")
                :find "find"
                (:marks-create :marks-goto) "mark"
                :focus-input "insert"
                (case focus
                  (:field :app-field) "insert"
                  :catcher (if suspended "normal" "insert")
                  "normal"))))

(defn consume? [effect] (contains? consumes (first effect)))

(def ^:private key-frame-commands
  #{"enterVisualMode" "enterVisualLineMode" "LinkHints.activateMode" "LinkHints.activateModeToOpenInNewTab"
    "LinkHints.activateModeToOpenInNewForegroundTab" "LinkHints.activateModeWithQueue"
    "LinkHints.activateModeToCopyLinkUrl"})

(defn command-frame [command info top? hidden?]
  (cond (:bg info) :bg
        top? :here
        (:top info) :top
        (and hidden? (not (key-frame-commands command))) :top
        :else :here))
