(ns varv.models
  "Model ids are PROVIDER/MODEL. The provider decides which engine runs turns."
  (:require [varv.sysenv :as sysenv]
            [varv.agy]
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
   "agy/gemini-4-neon-high" "agy/gemini-4-neon-medium" "agy/gemini-4-neon-low"
   "agy/gemini-helium-high" "agy/gemini-4-carbon-high"
   "openrouter/deepseek/deepseek-v4.1-flash"
   "codex/gpt-6.1-sol"])

(defn default-model []
  (or (sysenv/getenv "VARV_MODEL") opus))

(defn- script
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

(def capability-keys
  "Canonical runtime capabilities queried by callers instead of branching on provider names."
  #{:steerable? :persistent-process? :mcp-bridge? :effort? :resume? :usage-limits? :streaming?})

(def provider-capabilities
  "Typed capability contract per model provider."
  {"claude"     {:steerable? true  :persistent-process? true  :mcp-bridge? true  :effort? true  :resume? true  :usage-limits? true  :streaming? true}
   "agy"        {:steerable? true  :persistent-process? true  :mcp-bridge? true  :effort? false :resume? true  :usage-limits? false :streaming? true}
   "codex"      {:steerable? false :persistent-process? false :mcp-bridge? false :effort? false :resume? false :usage-limits? false :streaming? true}
   "openrouter" {:steerable? false :persistent-process? false :mcp-bridge? false :effort? false :resume? false :usage-limits? false :streaming? true}
   "script"     {:steerable? false :persistent-process? false :mcp-bridge? false :effort? false :resume? false :usage-limits? false :streaming? true}})

(defn capabilities
  "Capability map for a provider name, full PROVIDER/MODEL id, or engine map."
  [x]
  (cond
    (and (map? x) (:caps x)) (:caps x)
    (and (map? x) (:provider x)) (get provider-capabilities (:provider x))
    (string? x) (get provider-capabilities (first (str/split x #"/" 2)))
    :else nil))

(defn cap?
  "Whether provider, model id, or engine X supports capability K."
  [x k]
  (boolean (get (capabilities x) k)))

(defn engine [id]
  (let [[provider model] (str/split id #"/" 2)
        caps (get provider-capabilities provider)]
    (case provider
      "claude" {:kind :claude :provider provider :model model :caps caps}
      "agy" {:kind :agy :provider provider :model model :caps caps}
      "openrouter" {:kind :loop :provider provider :sample (llm/openrouter model) :caps caps}
      "codex" {:kind :loop :provider provider :sample (codex/sample model) :caps caps}
      "script" {:kind :loop :provider provider :sample (script model) :caps caps}
      (throw (ex-info (str "Unknown provider in " id "; use claude/, agy/, codex/, openrouter/ or script/") {})))))
