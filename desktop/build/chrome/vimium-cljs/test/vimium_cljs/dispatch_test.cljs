(ns vimium-cljs.dispatch-test
  (:require [cljs.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer-macros [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [vimium-cljs.commands :as commands]
            [vimium-cljs.config :as config]
            [vimium-cljs.dispatch :as d]
            [vimium-cljs.keys :as k]))

(def mappings (k/effective-mappings (k/mappings-text config/key-mappings)))
(def trie (k/trie mappings))
(def ctx {:trie trie :pass-keys "" :enabled true})

(defn key-of
  "What the content script hands decide for a keydown EV."
  [ev]
  (let [ks (k/key-string ev (:mapkeys mappings) false)]
    {:ks ks :esc? (k/escape? ev ks (not (contains? trie "<c-[>"))) :text? (d/edits-text? ev)}))

(def gen-text-event
  "Keydowns that directly satisfy edits-text? without gen/such-that."
  (gen/frequency
   [[6 (gen/fmap (fn [c] {:key (str c)}) gen/char-alphanumeric)]
    [2 (gen/fmap (fn [c] {:key (str c) :shift true}) (gen/elements "ABGJKVXYZ?:!{"))]
    [2 (gen/elements [{:key " "} {:key "Enter"} {:key "Backspace"} {:key "Delete"} {:key "Tab"}])]]))

(def gen-non-escape-event
  "Keydowns that are never Escape or Ctrl+[, constructed directly."
  (gen/frequency
   [[5 gen-text-event]
    [2 (gen/elements [{:key "ArrowLeft"} {:key "ArrowDown" :shift true} {:key "F5"} {:key "Shift" :shift true}])]
    [2 (gen/fmap (fn [[c m]] {:key (str c) m true}) (gen/tuple gen/char-alpha (gen/elements [:ctrl :alt :meta])))]]))

(def gen-escape-event (gen/elements [{:key "Escape"} {:key "[" :ctrl true}]))

(def gen-event
  "Keydowns as the browser reports them: characters, shifted ones, editing and named keys,
  a bare modifier, Ctrl/Alt/Meta chords, Escape and Ctrl+[."
  (gen/frequency
   [[7 gen-non-escape-event]
    [2 gen-escape-event]]))

(def gen-ctx
  (gen/hash-map :trie (gen/return trie)
                :pass-keys (gen/elements ["" "j" "jk" "<c-a>" "<c-j>"])
                :enabled (gen/frequency [[4 (gen/return true)] [1 (gen/return false)]])))

(def gen-focus (gen/elements [:page :field :catcher :app-field]))

(def modes [:normal :hints :visual :marks-create :marks-goto :find :focus-input])

(defn run
  "Feeds [focus event] pairs through decide from ST; returns [[state effect] ...]."
  ([st steps] (run ctx st steps))
  ([c st steps]
   (rest (reductions (fn [[s _] [focus ev]]
                       (let [{:keys [state effect]} (d/decide c s focus (key-of ev))] [state effect]))
                     [st nil] steps))))

(def gen-state
  "A state reached by a random run from any mode, typing suspended or not."
  (gen/let [mode (gen/elements modes)
            suspended gen/boolean
            prefix (gen/vector (gen/tuple gen-focus gen-event) 0 6)]
    (let [st (assoc d/initial :mode mode :suspended suspended)]
      (or (first (last (run st prefix))) st))))

(defspec typing-in-an-editor-is-never-taken 300
  (prop/for-all [c gen-ctx
                 st gen-state
                 focus (gen/elements [:field :catcher :app-field])
                 evs (gen/vector gen-non-escape-event 1 20)]
    (let [st (assoc st :mode :normal :suspended false)]
      (every? (fn [[_ effect]] (and (#{[:type] [:pass]} effect) (not (d/consume? effect))))
              (run c st (map vector (repeat focus) evs))))))

(defspec disabled-page-never-consumes-normal-mode-keys 300
  (prop/for-all [st gen-state
                 focus gen-focus
                 evs (gen/vector gen-event 1 15)]
    (let [disabled (assoc ctx :enabled false)
          st (assoc st :mode :normal)]
      (every? (fn [[_ effect]] (and (= [:pass] effect) (not (d/consume? effect))))
              (run disabled st (map vector (repeat focus) evs))))))

(defspec leaving-catcher-always-clears-suspended 300
  (prop/for-all [c gen-ctx
                 focus (gen/elements [:page :field :app-field])
                 ev gen-event]
    (let [{:keys [state]} (d/decide c (assoc d/initial :suspended true) focus (key-of ev))]
      (false? (:suspended state)))))

(defspec escape-always-lands-in-normal-mode 500
  (prop/for-all [c gen-ctx
                 st gen-state
                 focus gen-focus
                 ev gen-escape-event]
    (let [{:keys [state effect]} (d/decide c st focus (key-of ev))]
      (and (= :normal (:mode state)) (k/reset-state? (:keys state))
           (if (and (not (:enabled c)) (= :normal (:mode st)))
             (= [:pass] effect)
             (case focus
               :field (or (= [:blur] effect) (not= :normal (:mode st)))
               :app-field (or (= [:pass] effect) (not= :normal (:mode st)))
               :catcher (:suspended state)
               true))))))

(defspec escape-over-an-editor-stops-typing-without-blurring 300
  (prop/for-all [prefix (gen/vector gen-non-escape-event 0 10)
                 esc gen-escape-event]
    (let [steps (concat (map #(vector :catcher %) prefix) [[:catcher esc]])
          [st effect] (last (run d/initial steps))]
      (and (= [:suspend] effect) (:suspended st) (d/consume? effect)))))

(defspec an-app-field-gives-every-key-to-the-app 300
  (prop/for-all [evs (gen/vector gen-event 1 20)]
    (let [steps (run d/initial (map vector (repeat :app-field) evs))]
      (every? (fn [[_ effect]] (and (#{[:type] [:pass]} effect) (not (d/consume? effect)))) steps))))

(defspec catcher-after-app-field-still-suspends-on-escape 200
  (prop/for-all [evs (gen/vector gen-event 1 15)
                 esc gen-escape-event]
    (let [steps (run d/initial (map vector (repeat :app-field) evs))
          [st effect] (first (run (first (last steps)) [[:catcher esc]]))]
      (and (= [:suspend] effect) (:suspended st)))))

(defspec a-suspended-editor-never-gets-text 500
  (prop/for-all [st gen-state
                 evs (gen/vector gen-text-event 1 20)]
    (let [st (assoc st :mode :normal :suspended true)]
      (every? (fn [[_ effect]] (d/consume? effect))
              (take-while (fn [[_ effect]] (not= [:resume] effect))
                          (run st (map vector (repeat :catcher) evs)))))))

(defspec i-resumes-typing-and-the-editor-gets-keys-again 300
  (prop/for-all [evs (gen/vector gen-non-escape-event 1 15)]
    (let [st (assoc d/initial :suspended true)
          [[s1 e1] & more] (run st (map vector (repeat :catcher) (cons {:key "i"} evs)))]
      (and (= [:resume] e1) (not (:suspended s1))
           (every? (fn [[_ effect]] (#{[:type] [:pass]} effect)) more)))))

(defspec chords-pass-to-a-suspended-editor-unless-mapped 300
  (prop/for-all [c gen/char-alpha m (gen/elements [:ctrl :alt :meta])]
    (let [ev {:key (str c) m true}
          {:keys [effect]} (d/decide ctx (assoc d/initial :suspended true) :catcher (key-of ev))]
      (if (contains? trie (:ks (key-of ev)))
        (d/consume? effect)
        (= [:pass] effect)))))

(defspec command-frame-covers-all-top-and-hidden-combinations 300
  (prop/for-all [name (gen/elements (keys commands/by-name))
                 top? gen/boolean
                 hidden? gen/boolean]
    (let [info (commands/by-name name)
          where (d/command-frame name info top? hidden?)
          key-frame? (boolean (or (#{"enterVisualMode" "enterVisualLineMode"} name)
                                  (re-find #"^LinkHints\." name)))]
      (cond (:bg info) (= :bg where)
            top? (= :here where)
            (:top info) (= :top where)
            (and hidden? (not key-frame?)) (= :top where)
            :else (= :here where)))))

(deftest docs-scrolls-the-top-frame
  (is (= :top (d/command-frame "scrollDown" (commands/by-name "scrollDown") false true)))
  (is (= :here (d/command-frame "scrollDown" (commands/by-name "scrollDown") false false)) "a visible frame scrolls itself"))

(deftest examples
  (testing "on a page, mapped keys run commands and others pass"
    (is (= :command (first (:effect (d/decide ctx d/initial :page (key-of {:key "j"}))))))
    (is (= [:pass] (:effect (d/decide ctx d/initial :page (key-of {:key "q"}))))))
  (testing "a visible field: Escape blurs it, keys type"
    (is (= [:blur] (:effect (d/decide ctx d/initial :field (key-of {:key "Escape"})))))
    (is (= [:type] (:effect (d/decide ctx d/initial :field (key-of {:key "j"}))))))
  (testing "a Sheets cell being edited: Escape is Sheets'"
    (is (= [:pass] (:effect (d/decide ctx d/initial :app-field (key-of {:key "Escape"})))))
    (is (= [:type] (:effect (d/decide ctx d/initial :app-field (key-of {:key "j"}))))))
  (testing "a suspended Docs editor scrolls on j and swallows q"
    (let [st (assoc d/initial :suspended true)]
      (is (= "scrollDown" (get-in (d/decide ctx st :catcher (key-of {:key "j"})) [:effect 1 :command])))
      (is (= [:swallow] (:effect (d/decide ctx st :catcher (key-of {:key "q"})))))
      (is (= [:pass] (:effect (d/decide ctx st :catcher (key-of {:key "ArrowDown"})))) "arrows move the caret")))
  (testing "pass keys of an exclusion still reach a suspended editor"
    (is (= [:pass] (:effect (d/decide (assoc ctx :pass-keys "j") (assoc d/initial :suspended true) :catcher (key-of {:key "j"}))))))
  (testing "an excluded page's editor is left alone"
    (is (= [:pass] (:effect (d/decide (assoc ctx :enabled false) d/initial :catcher (key-of {:key "Escape"})))))
    (is (= [:pass] (:effect (d/decide (assoc ctx :enabled false) d/initial :field (key-of {:key "Escape"}))))))
  (testing "leaving a catcher clears :suspended"
    (is (false? (:suspended (:state (d/decide ctx (assoc d/initial :suspended true) :page (key-of {:key "j"})))))))
  (testing "what counts as text"
    (is (d/edits-text? {:key "a"}))
    (is (d/edits-text? {:key "Enter"}))
    (is (not (d/edits-text? {:key "a" :ctrl true})))
    (is (not (d/edits-text? {:key "ArrowLeft"})))))

(defn badge [st focus] (d/indicator {:mode (:mode st) :suspended (:suspended st) :focus focus}))

(defspec badge-says-normal-exactly-when-j-runs-a-command 400
  (prop/for-all [st gen-state focus gen-focus]
    (let [st (assoc st :keys k/initial)
          {:keys [effect]} (d/decide ctx st focus (key-of {:key "j"}))]
      (= (= "normal" (badge st focus)) (= :command (first effect))))))

(defspec badge-says-insert-while-typing-in-an-editor 300
  (prop/for-all [focus (gen/elements [:field :catcher :app-field])
                 evs (gen/vector gen-non-escape-event 1 20)]
    (every? (fn [[s _]] (= "insert" (badge s focus)))
            (run (assoc d/initial :mode :normal :suspended false) (map vector (repeat focus) evs)))))

(defspec escape-always-reaches-a-defined-mode 400
  (prop/for-all [st gen-state focus gen-focus esc gen-escape-event]
    (let [[[s effect]] (run st [[focus esc]])
          m (badge s focus)]
      (and (= :normal (:mode s))
           (if (#{:page :catcher} focus) (= "normal" m) (#{"normal" "insert"} m))
           (some? effect)))))

(deftest dispatch-generators-reach-key-scenarios
  (let [cs (gen/sample gen-ctx 40)]
    (is (some #(not (:enabled %)) cs) "reach: disabled ctx")
    (is (some #(seq (:pass-keys %)) cs) "reach: non-empty pass-keys")
    (is (some #(= "<c-a>" (:pass-keys %)) cs) "reach: modified pass-key")))

(deftest badge-names-each-mode
  (is (= ["hints" "visual" "visual-line" "find" "mark" "insert" "off" "hints"]
         [(d/indicator {:mode :hints}) (d/indicator {:mode :visual}) (d/indicator {:mode :visual :line true})
          (d/indicator {:mode :find}) (d/indicator {:mode :marks-goto})
          (d/indicator {:mode :focus-input :focus :page}) (d/indicator {:mode :normal :enabled false})
          (d/indicator {:mode :normal :hints? true})])))
