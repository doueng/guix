(ns palette-test
  (:require [clojure.test :refer [deftest is testing run-tests]]
            [clojure.string :as str]))
(load-file "desktop/bin/palette")

(alter-var-root #'keyleader/config-path (constantly (constantly "desktop/configs/keybindings/leader.edn")))
(alter-var-root #'keyguide/config-path (constantly (constantly "desktop/configs/keybindings/bindings.edn")))
(def grammar (keyleader/load-grammar))

(deftest the-focused-program-is-one-the-palette-knows
  (let [id (fn [ps] (select-keys (palette/program-of ps) [:id :pid]))]
    (is (= {:id :jjui :pid 4} (id [{:name "bash" :pid 1} {:name "jjui" :pid 4}])))
    (is (nil? (palette/program-of [{:name "pi" :pid 9}])))))

(deftest local-sources-precede-global-sources
  (let [sources (fn [ctx] (distinct (map :source (concat (palette/local-entries grammar ctx)
                                                         (palette/global-entries grammar ctx)))))]
    (is (= ["Kaj" "Desktop" "Guide" "Chrome"] (sources {:kind :kaj :program nil})))
    (is (= ["jjui" "Kaj" "Desktop" "Guide" "Chrome"] (sources {:kind :kaj :program {:id :jjui}})))
    (is (= ["Chrome" "Desktop" "Guide"] (sources {:kind :chrome})))
    (is (= "IntelliJ" (first (sources {:kind :idea}))))
    (is (= ["Desktop" "Guide" "Chrome"] (sources {:kind :desktop})))))

(deftest chrome-and-palette-config-invariants
  (testing "every chord in palette.edn :chrome is one roder can press"
    (doseq [e (palette/config :chrome) :when (:chord e)
            c (if (string? (:chord e)) [(:chord e)] (filter string? (:chord e)))]
      (is (seq (keyleader/chord-events c)) c)))
  (testing "global Chrome entries expose only url/api/bin actions, never chord-only entries"
    (let [all (vec (palette/config :chrome))
          global-idxs (keep #(some-> (re-matches #"chrome:(\d+)" (:value %)) second parse-long)
                            (palette/chrome-entries true))]
      (is (seq global-idxs))
      (is (every? #(let [e (nth all %)] (or (:url e) (:api e) (:bin e))) global-idxs))))
  (testing "with Chrome focused each Chrome row has a unique value"
    (let [chrome (filter #(= "Chrome" (:source %)) (palette/local-entries grammar {:kind :chrome}))]
      (is (= (count chrome) (count (distinct (map :value chrome)))))))
  (testing "every palette entry across all contexts has valid runner prefix and nonblank label/source"
    (let [runner-rx #"^(text|kaj|bin|desktop|chord|chrome|idea):.+"]
      (doseq [ctx [{:kind :kaj :program {:id :jjui}} {:kind :chrome} {:kind :idea} {:kind :desktop}]
              e (concat (palette/local-entries grammar ctx) (palette/global-entries grammar ctx))]
        (is (and (not (str/blank? (:label e))) (not (str/blank? (:source e)))
                 (re-matches runner-rx (str (:value e))))
            (pr-str e))))))

(deftest chords-release-in-reverse
  (is (= ["29:1" "42:1" "20:1" "20:0" "42:0" "29:0"] (keyleader/chord-events "ctrl+shift+t")))
  (is (= ["29:1" "109:1" "109:0" "29:0"] (keyleader/chord-events "ctrl+pagedown"))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
