#!/usr/bin/env snabb
;; Property: skill-refs reports exactly the references a skill names that the
;; world lacks. Oracle: each generated document carries its own answer key
;; (which path, make target or snabb task is missing, and on which line), built
;; from a random world, so the check is never asked to agree with itself.
;; Swarm: each case draws which kinds of item and context it uses.
;;   snabb desktop/build/checks/skill-refs-test.bb [NUM-TESTS] [SEED]
(require '[clojure.set :as set] '[clojure.string :as str]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])
(load-file (str (babashka.fs/parent *file*) "/skill-refs.bb"))

;; Segments start and end with a letter or digit, as the check reads a
;; trailing - or _ as punctuation.
(def alnum (gen/elements "abcgz019"))
(def word (gen/let [a alnum mid (gen/vector (gen/elements "abcdefgz019_-") 0 4) z alnum short? gen/boolean]
            (if short? (str a) (str a (str/join mid) z))))
(def plain-path
  (gen/let [root (gen/elements ["/" "~/" "/home/u/"])
            segs (gen/vector word 1 4)
            ext (gen/elements ["" ".md" ".bb" ".edn" "/"])]
    (str root (str/join "/" segs) ext)))
(def hole (gen/elements ["<name>" "<abs-path>" "NAME" "DATE" "SUITE" "{a,b}" "*" "$HOME" "<PKG>_DIR"]))
(def placeholder-path
  (gen/let [p plain-path h hole]
    (let [segs (str/split p #"/" -1)
          i (max 1 (dec (count segs)))]
      (str/join "/" (assoc segs i h)))))

;; An item is [kind text missing-ref-or-nil]; the world decides missing.
(defn item-gens [world]
  {:path (gen/fmap (fn [p] [:path p {:kind :path :ref p}]) plain-path)
   :known-path (gen/fmap (fn [p] [:path p nil]) (gen/elements (vec (:paths world))))
   :placeholder (gen/fmap (fn [p] [:path p nil]) placeholder-path)
   :url (gen/fmap (fn [p] [:url (str "https://example.org" (subs p (str/index-of p "/"))) nil]) plain-path)
   :make (gen/let [t (gen/one-of [(gen/elements (vec (:make world))) word])]
           [:cmd (str "make " t) (when-not ((:make world) t) {:kind :make :ref (str "make " t)})])
   :snabb (gen/let [t (gen/one-of [(gen/elements (vec (:snabb world))) word (gen/fmap #(str % ".bb") word)])]
            [:cmd (str "snabb " t) (when-not ((:snabb world) t) {:kind :snabb :ref (str "snabb " t)})])
   :flag (gen/fmap (fn [w] [:cmd (str "make -" w) nil]) word)
   :prose (gen/fmap (fn [w] [:prose w nil]) word)
   ;; `a`/b is two words joined by a slash, not a path.
   ;; `snabb`, `tern` are two spans, not the command snabb tern.
   :bare-tool (gen/let [t (gen/elements ["make" "snabb"])] [:prose (str "`" t "`") nil])
   :alternatives (gen/let [a word b word] [:prose (str "`" a "`/" b) nil])})

(def gen-world
  (gen/let [paths (gen/set plain-path {:min-elements 1 :max-elements 6})
            make (gen/set word {:min-elements 1 :max-elements 4})
            snabb (gen/set (gen/one-of [word (gen/fmap #(str % ".bb") word)]) {:min-elements 1 :max-elements 4})]
    {:paths paths :make make :snabb snabb}))

(defn render
  "Places an item in a context. A command counts only in code, a path
  anywhere."
  [[kind text miss] ctx]
  [(case (if (str/includes? text "`") :prose ctx) :inline (str "`" text "`") :quoted (str "(\"" text "\").") text)
   (when (or (= kind :path) (#{:inline :fence} ctx)) miss)])

(def gen-case
  (gen/let [world gen-world
            active (gen/not-empty (gen/set (gen/elements (keys (item-gens {:paths #{"/x"} :make #{"m"} :snabb #{"s"}})))))
            weights (gen/vector (gen/choose 1 10) (count active))
            nblocks (gen/frequency [[3 (gen/choose 1 4)] [2 (gen/choose 5 20)] [1 (gen/choose 21 80)]])]
    (let [gens (item-gens world)
          item (gen/frequency (mapv (fn [w a] [w (gens a)]) weights (vec active)))
          line (fn [ctxs] (gen/vector (gen/tuple item (gen/elements ctxs)) 1 4))
          block (gen/one-of [(gen/fmap (fn [l] [:prose [l]]) (line [:prose :inline :quoted]))
                             (gen/fmap (fn [ls] [:fence ls]) (gen/vector (line [:fence]) 0 4))])]
      (gen/fmap (fn [blocks] {:world world :blocks blocks}) (gen/vector block nblocks)))))

(defn document [{:keys [world blocks]}]
  (loop [[[kind ls] & more] blocks n 1 lines [] want #{}]
    (if-not kind
      {:text (str/join "\n" lines) :want want}
      (let [fence? (= kind :fence)
            body (for [l ls] (map (fn [[it ctx]] (render it ctx)) l))
            start (if fence? (inc n) n)
            miss (for [[i rendered] (map-indexed vector body)
                       [_ m] rendered :when m
                       :when (not (and (= :path (:kind m)) ((:paths world) (:ref m))))]
                   [(+ start i) (:ref m) (:kind m)])
            texts (map #(str/join " " (map first %)) body)]
        (recur more (+ start (count ls) (if fence? 1 0))
               (into lines (if fence? (concat ["```"] texts ["```"]) texts))
               (into want miss))))))

(def prop-exact
  (prop/for-all [c gen-case]
    (let [{:keys [text want]} (document c)
          w (:world c)
          got (set (map (juxt :line :ref :kind)
                        (problems text {:exists? (:paths w) :make (:make w) :snabb? (:snabb w)})))]
      (and (set/subset? want got)   ; every missing reference is reported
           (set/subset? got want))))) ; nothing present, exempt or in prose is

(let [[n seed] (map parse-long *command-line-args*)
      r (tc/quick-check (or n 300) prop-exact :seed (or seed (System/currentTimeMillis)))]
  (if (:pass? r)
    (println (str "skill-refs-test: ok (" (:num-tests r) " cases, seed " (:seed r) ")"))
    (do (prn (select-keys r [:seed :fail :shrunk])) (System/exit 1))))
