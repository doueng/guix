(ns roder.property-test
  "Properties of roder's engine, run through `roder sim --trace`
  (desktop/build/roder): whatever keys are pressed in whatever order and
  timing, applications never see a key pressed twice or released while up,
  nothing stays down once every key is up, the escape chord releases
  everything, and a letter typed with nothing else held arrives as itself."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.properties :as prop]
            [roder.gens.sequences :as gens]))

(def ^:private dir (fs/parent (fs/parent (fs/parent (fs/absolutize *file*)))))
(def roder (str (fs/path dir "zig-out" "bin" "roder")))
(def remap (str (fs/path dir ".." ".." "configs" "keybindings" "remap.edn")))

(def plain
  (into {} (for [c (map char (range (int \a) (inc (int \z))))]
             [(str c) (str/upper-case (str c))])))
(def escape-chord #{"lctl" "spc" "esc"})

(defn run
  "INPUT's events through `roder sim --trace`: one step per event, with the
  output events it caused and the engine state after it."
  [{:keys [events]}]
  (when-not (fs/exists? roder)
    (p/shell {:dir (str dir)} "guix" "shell" "-L" (str (fs/path dir ".." ".." ".." "modules"))
             "-e" "(@ (engstrand packages zig) zig-0.17)" "--" "zig" "build" "--release=safe"))
  (let [{:keys [exit out err]} @(p/process [roder "sim" "-c" remap "--trace"]
                                           {:in (str/join " " events) :out :string :err :string})]
    (when-not (zero? exit) (throw (ex-info (str "roder sim failed: " err) {:events events})))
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

(def ^:dynamic *reached*
  "The reach labels a property run saw, or nil outside one."
  nil)

(defn- reach!
  "Record the risky states step S reached, for the property's reach claims."
  [s phys app]
  (when *reached*
    (swap! *reached* into
           (cond-> []
             (pos? (get-in s [:state :unmods])) (conj :modifier-suppressed)
             (every? phys escape-chord) (conj :escape-chord-held)
             (and (= "tp" (:event s)) (seq app)) (conj :touch-while-a-key-is-down)
             (not= "-" (get-in s [:state :pending])) (conj :tap-hold-pending)
             (not= "base" (get-in s [:state :layer])) (conj :layer-active)))))

(defn- observe-steps
  [steps]
  (let [outs (set (mapcat (comp (partial map second) :outs) steps))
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

(defn check
  "What INPUT breaks, [] when every property holds."
  [input]
  (let [steps (run input)]
    (when *reached*
      (swap! *reached* into (:labels (observe-steps steps))))
    (loop [[s & ss] steps app #{} phys #{} problems []]
      (if-not s
        (let [{:keys [pending layer unmods] :as st} (:state (last steps))]
          (cond-> problems
            (seq app) (conj [:left-down app])
            (and st (or (pos? unmods) (not= "-" pending) (not= "base" layer))) (conj [:engine-not-idle-at-the-end st])))
        (let [[kind k] (token (:event s))
              phys' (case kind "d" (conj phys k) "u" (disj phys k) phys)
              escaped? (and (= kind "d") (escape-chord k) (every? phys' escape-chord))
              [app' bad] (reduce (fn [[a bad] [dir key]]
                                   (if (= dir "↓")
                                     [(conj a key) (cond-> bad (a key) (conj [:pressed-twice key]))]
                                     [(disj a key) (cond-> bad (not (a key)) (conj [:released-while-up key]))]))
                                 [app []] (:outs s))
              problems (cond-> (into problems (map #(conj % (:event s)) bad))
                         (not= (count app') (get-in s [:state :down]))
                         (conj [:trace-disagrees (:event s) app' (:state s)])
                         (and escaped? (seq app'))
                         (conj [:escape-left-down app' (:event s)])
                         (and (= kind "d") (plain k) (= #{k} phys') (= "-" (get-in s [:state :pending]))
                              (empty? app)
                              (not= [["↓" (plain k)]] (:outs s)))
                         (conj [:plain-letter-changed (:event s) (:outs s)])
                         (and (= "tp" (:event s)) (not= "-" (get-in s [:state :pending])))
                         (conj [:touch-left-pending (:state s)]))]
          (reach! s phys' app)
          (recur ss app' (if escaped? #{} phys') problems))))))

(defn observe
  "The engine state after each event, and labels for the paths that matter."
  [input]
  (observe-steps (run input)))

(def reach-claims
  "The risky states and observe labels 200 cases must visit for a pass to say anything about them."
  #{:modifier-suppressed :escape-chord-held :touch-while-a-key-is-down :tap-hold-pending :layer-active
    :escape-tapped :paren-tapped :cmd-copy-or-paste :cmd-backspace-macro :screenshot :touch-made-hold :escape-key})

(deftest property-keys-are-never-doubled-or-left-down
  (let [seed (some-> (System/getenv "PROP_SEED") parse-long)
        seen (atom #{})
        res (binding [*reached* seen]
              (apply tc/quick-check 200 (prop/for-all [input gens/gen-input] (empty? (check input)))
                     (when seed [:seed seed])))]
    (is (:pass? res) (str (pr-str (select-keys res [:seed :shrunk])) "\nReplay: PROP_SEED=" (:seed res) " FAST=1 snabb check"))
    (when (and (:pass? res) (not seed))
      (is (empty? (remove @seen reach-claims)) (str "200 cases never reached " (vec (remove @seen reach-claims)))))))

(deftest cmd-caps-c-copies-with-ctrl-held
  (is (= [["↓" "Insert"]] (filterv #(= "Insert" (second %)) (:outs (nth (run {:events ["d:lmet" "d:caps" "d:c" "u:c" "u:caps" "u:lmet" "t:300"]}) 2))))))
