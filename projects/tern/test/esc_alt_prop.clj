(require '[clojure.string :as str] '[tern.api :as t] '[tern.main] '[tern.default])
(tern.default/init!)
(def fails (atom []))
(def seed (or (some-> (System/getenv "TERN_TEST_SEED") parse-long) (System/currentTimeMillis)))
(def rng (java.util.Random. seed))
(defn pick [xs] (nth xs (.nextInt rng (count xs))))
(defn key! [k] (tern.main/handle-key k))
(def esc (tern.core/parse-key "ESC"))

(def unbound-alts [":" "i" "a" "o" "d" "X" "w" "h" "l" "u" "0" "A"])

(doseq [c unbound-alts]
  (let [{:keys [exact prefix?]} (tern.main/lookup [(tern.core/parse-key (str "M-" c))])]
    (when (or exact prefix?)
      (println "FAIL precondition: M-" c "is bound")
      (System/exit 1))))

(def alphabet ["i" "a" "o" "A" "I" "x" "d" "w" "b" "e" "h" "l" "j" "k" "u" "0" "$" "y" "p" "f" "v" "ESC"])

(defn script []
  (let [sub (vec (filter (fn [_] (< (.nextDouble rng) 0.6)) alphabet))
        sub (if (seq sub) sub ["x"])
        n (+ 5 (.nextInt rng 35))]
    (vec (for [_ (range n)]
           (if (< (.nextDouble rng) 0.3)
             [:unbound-alt (pick unbound-alts)]
             (pick sub))))))

(def runs (atom 0))

(defn run-keys
  [text sc inject-alt?]
  (key! esc) (key! esc)
  (doseq [r (map str "\"0123456789-.")] (tern.core/set-register! r ""))
  (let [h (tern.core/scratch! (str "esc-alt-" (swap! runs inc)) text)]
    (doseq [s sc]
      (if (vector? s)
        (when (and inject-alt? (= :idle (tern.core/state)))
          (key! (tern.core/parse-key (str "M-" (second s)))))
        (key! (tern.core/parse-key s))))
    (let [r {:text (tern.core/text 0 (tern.core/buf-len)) :cursor (tern.core/cursor) :mode (tern.core/mode)}]
      (key! esc) (key! esc)
      (tern.core/kill-buffer! h)
      r)))

(def cases (or (some-> (first *command-line-args*) parse-long) 200))
(def alt-seen (atom 0))
(def alt-in-insert (atom 0))
(dotimes [i cases]
  (let [text (str/join "\n" (for [_ (range (+ 1 (.nextInt rng 4)))] (pick ["abc def" "x" "" "hello world foo"])))
        sc (script)
        without-alt (run-keys text sc false)
        with-alt (run-keys text sc true)]
    (swap! alt-seen + (count (filter vector? sc)))
    (when (and (< (count @fails) 3) (not= without-alt with-alt))
      (swap! fails conj [:unbound-alt-not-inert i :script sc :without without-alt :with with-alt]))))

(let [h (tern.core/scratch! "esc-alt-insert" "hello world")]
  (key! (tern.core/parse-key "i"))
  (doseq [c ["d" "X" ":"]]
    (key! (tern.core/parse-key (str "M-" c)))
    (swap! alt-in-insert inc)
    (when (or (not= :insert (tern.core/mode)) (not= "hello world" (tern.core/text 0 (tern.core/buf-len))))
      (swap! fails conj [:insert-alt-leaked c (tern.core/mode) (tern.core/text 0 (tern.core/buf-len))])))
  (key! esc)
  (key! (tern.core/parse-key ":"))
  (when (not= :cmdline (tern.core/mode))
    (swap! fails conj [:distinct-esc-colon-failed (tern.core/mode)]))
  (key! esc)
  (tern.core/kill-buffer! h))

(when (< @alt-seen cases) (swap! fails conj [:reach :alt-seen @alt-seen]))
(when (< @alt-in-insert 3) (swap! fails conj [:reach :alt-in-insert @alt-in-insert]))

(let [ran (atom 0)]
  (tern.core/scratch! "esc-alt-bound" "abc")
  (t/bind! :global "M-y" (fn [] (swap! ran inc)))
  (key! (tern.core/parse-key "M-y"))
  (when (not= [1 "abc"] [@ran (tern.core/text 0 (tern.core/buf-len))])
    (swap! fails conj [:bound-alt-failed @ran (tern.core/text 0 (tern.core/buf-len))])))

(if (seq @fails)
  (do (println "FAIL esc_alt_prop seed" seed) (doseq [f @fails] (prn f)) (flush) (System/exit 1))
  (do (println "esc_alt_prop: ok," cases "cases," @alt-seen "unbound Alt keys inert, seed" seed) (flush) (System/exit 0)))
