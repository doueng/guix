(ns spejare.gate
  (:require [babashka.process :as process]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [spejare.paths :as paths]))

(def modes [:read-only-annotate :assisted-control :caged-background])
(def kinds [:annotate :clear-annotations
            :pointer-click :pointer-move :pointer-scroll :pointer-drag
            :key-type :key-chord
            :form-submit :credential-inject :payment-confirm])
(def decisions [:ok :read-only-violation :stale-version :human-preempted
                :approval-required :invalid-action])
(def shapes [:ring :box :arrow :label])

(def abi-version 2)

(def ^:private bin-path (delay (paths/gate (System/getenv) paths/project)))

(defn- start []
  (when-not (.exists (io/file @bin-path))
    (throw (ex-info (str "no " @bin-path ": run bazel build //projects/spejare:spejare_gate, or zig build in " paths/project)
                    {:error :unavailable})))
  (let [proc (process/process [@bin-path] {:err :inherit})]
    {:proc proc :in (io/writer (:in proc)) :out (io/reader (:out proc))}))

(defonce ^:private core (atom nil))
(def ^:private lock (Object.))

(defn ask
  [line]
  (locking lock
    (let [{:keys [in out]} (or @core (reset! core (start)))]
      (.write in (str line "\n"))
      (.flush in)
      (or (some-> (.readLine out) parse-long)
          (do (reset! core nil)
              (throw (ex-info "spejare-gate gave no answer" {:error :unavailable})))))))

(defn close!
  []
  (locking lock
    (when-let [{:keys [in proc]} @core]
      (.close in)
      @proc
      (reset! core nil))
    nil))

(def ^:private checked-abi
  (delay (let [have (ask "abi")]
           (when-not (= abi-version have)
             (throw (ex-info (str "spejare-gate speaks ABI " have ", not " abi-version ": rebuild it")
                             {:error :unavailable}))))))

(defn- question [& words]
  @checked-abi
  (let [n (ask (str/join " " words))]
    (or (get decisions n)
        (throw (ex-info (str "spejare-gate answered " n) {:error :unavailable})))))

(defn- code
  [table x]
  (let [i (.indexOf ^java.util.List table x)]
    (if (neg? i) (count table) i)))

(defn- flag [x] (if (true? x) 1 0))

(defn hash-hex
  [s]
  (when-let [[_ digits] (re-matches #"(?:0x)?([0-9a-fA-F]{1,16})" (str s))]
    (str (subs "0000000000000000" (count digits)) (str/lower-case digits))))

(defn enter-mode
  ([mode valid-cap] (enter-mode mode valid-cap false))
  ([mode valid-cap cage-isolated]
   (question "enter" (code modes mode) (flag valid-cap) (flag cage-isolated))))

(defn decide-complete
  [mutated evidence-verified]
  (question "complete" (flag mutated) (flag evidence-verified)))

(defn decide
  "The Decision on one proposed action. A missing hash is a stale frame's
  problem, not a match: it throws."
  [{:keys [mode kind expected-hash current-hash preempted valid-cap]}]
  (let [e (hash-hex expected-hash)
        c (hash-hex current-hash)]
    (when-not (and e c)
      (throw (ex-info "no frame hash to compare" {:error :unavailable})))
    (question "decide" (code modes mode) (code kinds kind) e c (flag preempted) (flag valid-cap))))

(def ^:private frame-independent-hash "0")

(defn decide-draw
  [kind]
  (decide {:mode :read-only-annotate
           :kind kind
           :expected-hash frame-independent-hash
           :current-hash frame-independent-hash}))

(defn decide-mark
  [{:keys [kind x y r w h x1 y1 x2 y2]} [out-w out-h] index]
  (let [[a b c d] (case kind
                    :ring [x y r 0]
                    :box [x y w h]
                    :arrow [x1 y1 x2 y2]
                    [x y 0 0])]
    (if (every? integer? [a b c d out-w out-h])
      (question "mark" (code shapes kind) a b c d out-w out-h index)
      :invalid-action)))
