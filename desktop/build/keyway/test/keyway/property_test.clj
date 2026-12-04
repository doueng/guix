(ns keyway.property-test
  "Properties of keyway's engine, run through `keyway sim --trace`
  (desktop/build/keyway): whatever keys are pressed in whatever order and
  timing, applications never see a key pressed twice or released while up,
  nothing stays down once every key is up, the escape chord releases
  everything, and a letter typed with nothing else held arrives as itself."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.properties :as prop]
            [keyway.gens.sequences :as gens]))

(def ^:private dir (fs/parent (fs/parent (fs/parent (fs/absolutize *file*)))))
(def keyway (str (fs/path dir "zig-out" "bin" "keyway")))
(def remap (str (fs/path dir ".." ".." "configs" "keybindings" "remap.edn")))

(def modifier-outs #{"LShift" "RShift" "LCtrl" "RCtrl" "LAlt" "RAlt" "LGui" "RGui"})
(def plain {"a" "A" "f" "F" "h" "H"})
(def escape-chord #{"lctl" "spc" "esc"})

(defn run
  "INPUT's events through `keyway sim --trace`: one step per event, with the
  output events it caused and the engine state after it."
  [{:keys [events]}]
  (when-not (fs/exists? keyway)
    (p/shell {:dir (str dir)} "guix" "shell" "-L" (str (fs/path dir ".." ".." ".." "modules"))
             "-e" "(@ (engstrand packages zig) zig-0.17)" "--" "zig" "build" "--release=safe"))
  (let [{:keys [exit out err]} @(p/process [keyway "sim" "-c" remap "--trace"]
                                           {:in (str/join " " events) :out :string :err :string})]
    (when-not (zero? exit) (throw (ex-info (str "keyway sim failed: " err) {:events events})))
    (loop [[l & ls] (str/split-lines out) evs events outs [] acc []]
      (cond
        (nil? l) acc
        (str/starts-with? l "out:") (recur ls evs (conj outs [(subs l 4 5) (subs l 5)]) acc)
        (str/starts-with? l "st:")
        (let [[pending layer app down unmods] (str/split (subs l 3) #" ")]
          (recur ls (rest evs) []
                 (conj acc {:event (first evs) :outs outs
                            :state {:pending pending :layer layer :app app
                                    :down (parse-long down) :unmods (parse-long unmods)}})))
        :else (recur ls evs outs acc)))))

(defn- token [e] (let [[k v] (str/split e #":" 2)] [k v]))

(defn check
  "What INPUT breaks, [] when every property holds."
  [input]
  (let [steps (run input)]
    (loop [[s & ss] steps app #{} phys #{} problems []]
      (if-not s
        (cond-> problems (seq app) (conj [:left-down app]))
        (let [[kind k] (token (:event s))
              phys' (case kind "d" (conj phys k) "u" (disj phys k) phys)
              [app' bad] (reduce (fn [[a bad] [dir key]]
                                   (if (= dir "↓")
                                     [(conj a key) (cond-> bad (a key) (conj [:pressed-twice key]))]
                                     [(disj a key) (cond-> bad (not (a key)) (conj [:released-while-up key]))]))
                                 [app []] (:outs s))
              problems (cond-> (into problems (map #(conj % (:event s)) bad))
                         (not= (count app') (get-in s [:state :down]))
                         (conj [:trace-disagrees (:event s) app' (:state s)])
                         (and (= kind "d") (escape-chord k) (every? phys' escape-chord) (seq app'))
                         (conj [:escape-left-down app' (:event s)])
                         (and (= kind "d") (plain k) (= #{k} phys') (= "-" (get-in s [:state :pending]))
                              (empty? (remove modifier-outs app)) (empty? (filter modifier-outs app))
                              (not= [["↓" (plain k)]] (:outs s)))
                         (conj [:plain-letter-changed (:event s) (:outs s)])
                         (and (= "tp" (:event s)) (not= "-" (get-in s [:state :pending])))
                         (conj [:touch-left-pending (:state s)]))]
          (recur ss app' phys' problems))))))

(defn observe
  "The engine state after each event, and labels for the paths that matter."
  [input]
  (let [steps (run input)
        outs (set (mapcat (comp (partial map second) :outs) steps))
        kind (fn [e] (let [[k v] (token e)]
                       (case k
                         "d" (cond (#{"caps" "lsft" "rsft"} v) :press-tap-hold
                                   (#{"lalt" "ralt" "lmet" "rmet"} v) :press-layer
                                   :else :press-key)
                         "u" :release
                         "t" (if (> (parse-long v) 200) :wait-long :wait)
                         "ls" :focus
                         "tp" :touch)))]
    {:steps (for [{:keys [event state]} steps]
              {:state [(not= "-" (:pending state)) (:layer state) (:app state) (min 3 (:down state)) (pos? (:unmods state))]
               :action (kind event)})
     :labels (cond-> #{}
               (outs "Escape") (conj :escape-tapped)
               (outs "Kb9") (conj :paren-tapped)
               (outs "Insert") (conj :cmd-copy-or-paste)
               (outs "Home") (conj :cmd-backspace-macro)
               (outs "SysReq") (conj :screenshot)
               (some #(and (= "tp" (:event %)) (seq (:outs %))) steps) (conj :touch-made-hold)
               (some #(= (:event %) "d:esc") steps) (conj :escape-key))}))

(deftest property-keys-are-never-doubled-or-left-down
  (let [res (tc/quick-check 200 (prop/for-all [input gens/gen-input] (empty? (check input))))]
    (is (:pass? res) (pr-str (select-keys res [:seed :shrunk])))))

(deftest cmd-caps-c-copies-with-ctrl-held
  (is (= [["↓" "Insert"]] (filterv #(= "Insert" (second %)) (:outs (nth (run {:events ["d:lmet" "d:caps" "d:c" "u:c" "u:caps" "u:lmet" "t:300"]}) 2))))))
