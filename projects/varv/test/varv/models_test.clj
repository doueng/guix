(ns varv.models-test
  (:require [varv.models :as models]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- reply [steps]
  (let [file (str (fs/create-temp-file {:suffix ".edn"}))
        pieces (atom [])]
    (try
      (spit file (pr-str steps))
      (let [r ((:sample (models/engine (str "script/" file))) nil {:on-text #(swap! pieces conj %)})]
        {:pieces @pieces :content (get-in r [:message :content])})
      (finally (fs/delete-if-exists file)))))

(deftest a-script-step-streams-its-text-in-the-chunks-it-names
  (let [{:keys [pieces content]} (reply [{:text "one two three four five" :chunks 3}])]
    (is (= 3 (count pieces)))
    (is (= "one two three four five" (str/join pieces) content)))
  (is (= ["hello"] (:pieces (reply ["hello"]))))
  (is (= ["ab"] (:pieces (reply [{:text "ab" :chunks 1}])))))

(deftest runtime-capability-contracts-cover-every-provider-and-available-model
  (doseq [[provider caps] models/provider-capabilities]
    (is (= models/capability-keys (set (keys caps))) (str provider " declares every capability key"))
    (is (every? boolean? (vals caps)) (str provider " capabilities are booleans")))
  (doseq [id models/available
          :let [eng (models/engine id)]]
    (is (= (models/capabilities id) (:caps eng)) (str id " engine carries its provider capabilities"))
    (is (models/cap? eng :streaming?) (str id " supports streaming")))
  (is (models/cap? "claude/claude-opus-5-6" :steerable?))
  (is (models/cap? "claude/claude-opus-5-6" :effort?))
  (is (models/cap? "agy/gemini-4-neon-high" :steerable?))
  (is (not (models/cap? "agy/gemini-4-neon-high" :effort?)))
  (is (not (models/cap? "codex/gpt-6.1-sol" :mcp-bridge?)))
  (is (thrown? clojure.lang.ExceptionInfo (models/engine "unknown/foo"))))
