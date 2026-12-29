(ns spejare.router
  "Hybrid Host Model Router: holds API keys strictly on the host, routes
  :planner, :grounder, :verifier, and :safety-vet roles, scrubs secrets from
  all outbound prompts, and automatically downgrades to local-only when a
  private window is in view."
  (:require [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.walk :as walk]
            [spejare.ctrl.protocol :as proto]
            [spejare.perceive :as perceive]
            [spejare.prefs :as prefs]
            [spejare.redact :as redact])
  (:import [java.util Base64]))

(def ^:private timeout-ms 30000)

(def ^:private local-client
  (delay (http/client (assoc http/default-client-opts :follow-redirects :never))))

(defn config
  [env pref-overrides]
  (let [p (prefs/load-prefs env pref-overrides)
        tiers (perceive/config env)
        or-key (perceive/openrouter-key env)
        extra (when (and or-key (>= (count or-key) 8)) [or-key])
        secrets (->> (concat (:secrets tiers) extra) distinct (sort-by (comp - count)) vec)]
    {:prefs p
     :privacy (:privacy p)
     :tiers (assoc tiers :secrets secrets)
     :secrets secrets
     :cloud-planner (when (and or-key (not= :local-only (:privacy p)))
                      {:endpoint (:planner-endpoint p)
                       :model (:planner-model p)
                       :key or-key})
     :local-planner (:local-vlm tiers)}))

(defn- scrub-deep [secrets x]
  (walk/postwalk #(if (string? %) (redact/scrub secrets %) %) x))

(defn- attach-image [messages ^bytes png]
  (if-not (and png (seq messages))
    messages
    (let [b64 (.encodeToString (Base64/getEncoder) png)
          last-msg (peek messages)
          txt (str (:content last-msg))]
      (conj (pop messages)
            (assoc last-msg :content
                   [{:type "text" :text txt}
                    {:type "image_url" :image_url {:url (str "data:image/png;base64," b64)}}])))))

(defn- post-chat
  [{:keys [endpoint model key]} system messages max-tokens local?]
  (let [headers (cond-> {"Content-Type" "application/json"}
                  key (assoc "Authorization" (str "Bearer " key)))
        full-msgs (into (if system [{:role "system" :content system}] []) messages)
        body {:model model
              :max_tokens (or max-tokens 512)
              :temperature 0.1
              :messages full-msgs}
        opts (cond-> {:headers headers
                      :body (json/generate-string body)
                      :throw false
                      :timeout timeout-ms}
               local? (assoc :client @local-client))]
    (try
      (let [{:keys [status body]} (http/post endpoint opts)]
        (if (= 200 status)
          (let [parsed (json/parse-string body)
                text (get-in parsed ["choices" 0 "message" "content"])]
            (if (string? text)
              {:ok true :model model :text text}
              {:ok false :error :empty-response}))
          {:ok false :error :http-error :status status}))
      (catch Exception e
        {:ok false :error :transport-error :reason (ex-message e)}))))

(defn select-planner
  "Picks the planner backend honoring privacy and private-window downgrade."
  [{:keys [privacy cloud-planner local-planner]} private?]
  (cond
    (or private? (= :local-only privacy))
    (if local-planner
      {:route :local :backend local-planner :local? true}
      {:route :blocked :error :privacy-blocked
       :reason "private window or local-only privacy active, and SPEJARE_LOCAL_VLM_URL is not set"})

    cloud-planner
    {:route :cloud :backend cloud-planner :local? false}

    local-planner
    {:route :local :backend local-planner :local? true}

    :else
    {:route :unavailable :error :no-planner
     :reason "no planner configured: set OPENROUTER_API_KEY (~/.env/open_router) or SPEJARE_LOCAL_VLM_URL"}))

(defn plan!
  "Routes one planner turn through the host gateway. Scrubs secrets from all
  outbound messages and checks CANCEL? before and after inference."
  [{:keys [secrets] :as router} {:keys [system messages png private? max-tokens cancel?]}]
  (if (and cancel? (cancel?))
    {:ok false :error :cancelled}
    (let [{:keys [route backend local? error reason]} (select-planner router private?)]
      (if error
        {:ok false :error error :reason reason :route route}
        (let [clean-sys (when system (redact/scrub secrets system))
              clean-msgs (scrub-deep secrets (if (and png (not private?))
                                               (attach-image (vec messages) png)
                                               (vec messages)))
              t0 (System/nanoTime)
              res (post-chat backend clean-sys clean-msgs max-tokens local?)
              ms (long (quot (- (System/nanoTime) t0) 1000000))]
          (if (and cancel? (cancel?))
            {:ok false :error :cancelled :ms ms}
            (assoc res :route route :ms ms)))))))

(defn ground
  "Routes UI grounding through perceive/locate, stripping cloud vision when a
  private window is visible or privacy is :local-only."
  [{:keys [tiers privacy]} prompt obs image]
  (let [private? (or (= :local-only privacy) (proto/private-visible? obs nil))
        safe-tiers (cond-> tiers private? (dissoc :d1 :jev))]
    (perceive/locate safe-tiers prompt (proto/mask-private obs) image)))

(defn verify-visual
  "Routes 2-image visual postcondition verification, refusing cloud egress when
  private or local-only."
  [{:keys [tiers privacy]} before-png after-png condition private?]
  (when-not (or private? (= :local-only privacy))
    (perceive/verify-change tiers before-png after-png condition)))

(defn safety-vet
  "Routes local-VLM second-opinion risk check (loopback-only, fail-closed)."
  [{:keys [tiers]} context]
  (when (:local-vlm tiers)
    (perceive/second-opinion tiers context)))
