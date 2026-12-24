(ns varv.models
  "Model ids are PROVIDER/MODEL. The provider decides which engine runs turns."
  (:require [varv.sysenv :as sysenv]
            [varv.claude]
            [varv.codex :as codex]
            [varv.llm :as llm]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def opus
  "The newest Opus, named in full: Claude Code's `opus` alias trails a release (2.1.321 still maps it to
  claude-opus-5-5), so defaults that should track the top Opus point here instead."
  "claude/claude-opus-5-6")

(def available
  [opus "claude/claude-opus-5-5" "claude/claude-fable-5-2" "claude/claude-haiku-5-5" "claude/claude-sonnet-5-5"
   "openrouter/deepseek/deepseek-v4.1-flash"
   "codex/gpt-6.1-sol"])

(defn default-model []
  (or (sysenv/getenv "VARV_MODEL") opus))

(defn- script
  "Replies read in order from an EDN file of steps: a string answers, {:code ...}
  calls the clojure tool, and {:text ...} answers too. A map step's :usage is
  the request's usage record, and {:text ... :chunks n :chunk-ms ms} streams
  the text in n pieces ms apart, as a model does. For tests and demos."
  [path]
  (let [steps (atom (edn/read-string (slurp path)))]
    (fn [_ {:keys [on-text]}]
      (let [step (or (first @steps) "(script exhausted)")
            text (if (string? step) step (:text step))
            chunks (max 1 (min (count (str text)) (or (:chunks step) 1)))
            size (quot (+ (count (str text)) (dec chunks)) chunks)]
        (swap! steps rest)
        (if text
          (do (doseq [[i piece] (map-indexed vector (map (partial apply str) (partition-all size text)))]
                (when (and (pos? i) (:chunk-ms step)) (Thread/sleep (long (:chunk-ms step))))
                (on-text piece))
              {:message {:role "assistant" :content text} :usage (:usage step)})
          {:message {:role "assistant" :content ""
                     :tool_calls [{:id (str (random-uuid)) :type "function"
                                   :function {:name "clojure" :arguments (json/generate-string (select-keys step [:code]))}}]}
           :usage (:usage step)})))))

(defn engine [id]
  (let [[provider model] (str/split id #"/" 2)]
    (case provider
      "claude" {:kind :claude :model model}
      "openrouter" {:kind :loop :sample (llm/openrouter model)}
      "codex" {:kind :loop :sample (codex/sample model)}
      "script" {:kind :loop :sample (script model)}
      (throw (ex-info (str "Unknown provider in " id "; use claude/, codex/, openrouter/ or script/") {})))))
