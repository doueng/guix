(ns spejare.mcp
  "spejare for coding agents: an MCP server, JSON-RPC 2.0 as one line of JSON per
  message on stdin and stdout. Logs go to stderr. It opens no socket of its own.

  An agent is trusted less than the person at the CLI. On top of spejare-gate
  and biogate, `policy` keeps it out of terminals, password managers and
  approval prompts, and makes every step in a code editor ask. It is checked
  before the broker starts, so a hopeless request never bothers the person, and
  again at each action, since the desktop changes while an approval waits."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [spejare.biogate :as biogate]
            [spejare.broker :as broker]
            [spejare.facts :as facts]
            [spejare.gate :as gate]
            [spejare.keys :as keys]
            [spejare.local :as local]
            [spejare.perceive :as perceive]
            [spejare.redact :as redact]
            [spejare.segel :as segel])
  (:import [java.util Base64]))

(def off-limits
  "Names of the apps no agent may control. varvpopup is a Kaj window that has
  Kaj in neither its class nor its title."
  {:terminal ["kaj" "varvpopup" "foot" "ghostty" "alacritty" "kitty" "wezterm" "xterm" "tmux"]
   :password-manager ["keepass" "keepassxc" "1password" "bitwarden" "pass" "gopass"]
   :system-prompt ["polkit" "pinentry" "biogate" "greetd"]})

(def editors ["code" "cursor" "emacs" "nvim" "vim" "zed" "intellij" "idea"])

(defn- whole-word? [s word]
  (boolean (re-find (re-pattern (str "(?<![\\p{L}\\p{N}])" word "(?![\\p{L}\\p{N}])")) s)))

(defn off-limits-kind
  "The off-limits kind of a window, or nil. A class matches on any part, since
  Kaj's is dev.engstrand.KajPane; a title is prose, where only a whole word
  counts, or a passport form would be a password manager."
  [{:keys [class label]}]
  (let [class (str/lower-case (str class))
        title (str/lower-case (str label))]
    (some (fn [[kind names]]
            (when (some #(or (str/includes? class %) (whole-word? title %)) names) kind))
          off-limits)))

(defn- editor? [{:keys [class]}]
  (let [class (str/lower-case (str class))]
    (boolean (some #(whole-word? class %) editors))))

(defn policy
  "What an agent may do to WINDOWS, those one action touches: {:verdict :allow},
  {:verdict :confirm} when each step needs its own biogate approval, or
  {:verdict :refuse :refusal :reason}. A window nobody can name is nil and
  refused, since it may be anything."
  [windows]
  (if-let [[id kind] (some #(when-let [k (off-limits-kind %)] [(:id %) k]) windows)]
    {:verdict :refuse :refusal :off-limits-app
     :reason (str id " is a " (str/replace (name kind) "-" " ") ", which agents may not control")}
    (cond
      (or (empty? windows) (some nil? windows))
      {:verdict :refuse :refusal :unknown-window :reason "no known window is there"}
      (some editor? windows) {:verdict :confirm}
      :else {:verdict :allow})))

(defn- private?
  "Whether neither the title nor the pixels of a window may leave the host."
  [w]
  (or (:hidden w) (contains? #{:password-manager :system-prompt} (off-limits-kind w))))

(defn- mask [w] (if (private? w) (assoc w :label "[hidden]" :hidden true) w))

(defn- focused [{:keys [elements]}] (some #(when (:focused %) %) elements))

(defn- window-at [{:keys [elements]} [px py]]
  (last (filter (fn [{:keys [x y w h]}] (and (<= x px (+ x w -1)) (<= y py (+ y h -1)))) elements)))

(defn- focused-region
  "The part of the focused window that is on the output, or nil."
  [{[out-w out-h] :output :as obs}]
  (when-let [{:keys [x y w h]} (focused obs)]
    (let [x1 (max 0 x) y1 (max 0 y)
          w (- (min out-w (+ x w)) x1)
          h (- (min out-h (+ y h)) y1)]
      (when (and (pos? w) (pos? h)) {:x x1 :y y1 :w w :h h}))))

(defn- shows-private?
  "Whether a picture of REGION could show a private window. One that is covered
  counts too: a window may be translucent."
  [{:keys [elements]} {:keys [x y w h]}]
  (boolean (some #(and (private? %)
                       (< (:x %) (+ x w)) (< x (+ (:x %) (:w %)))
                       (< (:y %) (+ y h)) (< y (+ (:y %) (:h %))))
                 elements)))

;; What biogate's prompt shows whole, and no more than the broker sends at once.
(def ^:private chunk 16)
(def ^:private frame-tries 5)

(defn- escalate
  "STEP as steps that each need an approval of their own. The broker types under
  the session's approval alone, so text becomes chords that count as a submit."
  [{:keys [do kind text] :as step}]
  (if (= :type do)
    (for [part (partition-all chunk (map vector (:keys step) text))]
      {:do :press :keys (mapv first part) :kind :form-submit
       :label (str "type \"" (apply str (map second part)) "\"")})
    [(cond-> step (not= :payment-confirm kind) (assoc :kind :form-submit))]))

(defn- guard
  "PORT with the policy checked on the very frame each action lands on.
  CONFIRMED is the class of the editor whose steps all ask, or nil."
  [{:keys [observe! act! approve!] :as port} confirmed]
  (assoc port
         :approve! (fn [rule payload]
                     (approve! rule (cond-> payload (and confirmed (:host payload)) (assoc :host confirmed))))
         :act! (fn [{:keys [window hash]} action]
                 (loop [tries frame-tries]
                   (let [obs (observe!)
                         now (if window
                               (some #(when (= window (:window %)) (:hash %)) (:elements obs))
                               (:hash obs))
                         {:keys [verdict refusal reason]}
                         (policy [(if (:keys action) (focused obs) (window-at obs (or (:move action) (:cursor obs))))])]
                     (cond
                       (not= hash now) :stale
                       (= :refuse verdict) (throw (ex-info (name refusal) {:refusal refusal :reason reason}))
                       (and (= :confirm verdict) (not confirmed) (not (:move action)))
                       (throw (ex-info "approval-required" {:refusal :approval-required
                                                           :reason "a code editor came up; ask again"}))
                       ;; The hash of the whole frame ties the action to the focus and layout just
                       ;; checked. A video elsewhere changes it too, hence the tries.
                       :else (let [answer (act! {:window nil :hash (:hash obs)} action)]
                               (if (and (= :stale answer) (< 1 tries))
                                 (recur (dec tries))
                                 answer))))))))

(defn- aim
  "The windows STEP would touch on OBS, and how many places it could mean."
  [{:keys [locate]} obs {:keys [do target]}]
  (if (= :click do)
    (let [{:keys [rects]} (locate target obs)]
      {:places (count rects)
       :windows (vec (mapcat (fn [{:keys [id x y w h]}]
                               (cons (window-at obs [(+ x (quot (or w 0) 2)) (+ y (quot (or h 0) 2))])
                                     (when id (filter #(= id (:id %)) (:elements obs)))))
                             rects))})
    {:places 1 :windows [(focused obs)]}))

(defn- control! [{:keys [observe!] :as port} task step]
  (let [{:keys [places windows]} (aim port (observe!) step)
        {:keys [verdict refusal reason]} (policy windows)]
    (cond
      (= :off-limits-app refusal) {:status :refused :refusal refusal :reason reason :actions 0}
      (not= 1 places) {:status :refused :refusal :target-unclear :actions 0
                       :reason (str places " places match: " (:target step))}
      (= :refuse verdict) {:status :refused :refusal refusal :reason reason :actions 0}
      (= :confirm verdict) (broker/control! (guard port (:class (some #(when (editor? %) %) windows))) task (escalate step))
      :else (broker/control! (guard port nil) task [step]))))

(defn- invalid! [message] (throw (ex-info message {:rpc -32602})))

(defn- only-step
  "The one step PROMPT is. A target that reads as several would smuggle in steps
  the policy has not seen."
  [prompt]
  (let [[step & more] (local/steps prompt)]
    (if (and step (not more)) step (invalid! "not a single target or chord"))))

(defn- look [{:keys [observe!]} {:strs [find]}]
  (let [{:keys [output elements]} (observe!)
        wanted (str/lower-case (or find ""))]
    {:output output
     ;; Masked before the search, or find could spell out a hidden title.
     :windows (for [{:keys [id label class focused x y w h]} (map mask elements)
                    :when (some #(str/includes? (str/lower-case (str %)) wanted) [label class])]
                {:id id :title label :class class :focused (boolean focused) :geometry {:x x :y y :w w :h h}})}))

(defn- screenshot [{:keys [observe! capture!]} env]
  (if (not= "1" (get env "SPEJARE_MCP_ALLOW_SCREENSHOT"))
    {:status :refused :refusal :screenshots-off
     :reason "the person has not set SPEJARE_MCP_ALLOW_SCREENSHOT=1 for this server"}
    (let [obs (observe!)
          region (focused-region obs)]
      (cond
        (nil? region) {:status :refused :refusal :unknown-window :reason "no window on the screen has the focus"}
        (shows-private? obs region) {:status :refused :refusal :off-limits-app
                                     :reason "a password manager or system prompt is in view"}
        :else (let [png (capture! obs region)
                    after (observe!)]
                (cond
                  (nil? png) {:status :failed :reason "grim took no picture"}
                  (or (not= region (focused-region after)) (shows-private? after region))
                  {:status :refused :refusal :stale-version :reason "the windows changed during the picture"}
                  :else {:status :done :png png}))))))

(defn- text-arg [description longest]
  {:type "string" :description description :minLength 1 :maxLength longest})

(defn- schema [required properties]
  {:type "object" :properties properties :required required :additionalProperties false})

(def ^:private control-note
  " The person approves each call. Terminals, password managers and system prompts are refused; in a code editor every step asks again.")

(def tools
  [{:name "look"
    :description "Lists the windows on the screen: id, title, class, focus and geometry. Titles of password managers are hidden."
    :inputSchema (schema [] {:find (text-arg "Only windows whose title or class contains this." 200)})}
   {:name "annotate"
    :description "Draws a circle, box, arrow or label on the screen for the person, e.g. 'circle the budget window' or 'box 100,200 300x80'. Touches nothing."
    :inputSchema (schema ["prompt"] {:prompt (text-arg "What to mark, and how." 500)})}
   {:name "clear"
    :description "Removes the marks annotate drew."
    :inputSchema (schema [] {})}
   {:name "click"
    :description (str "Left-clicks one place." control-note)
    :inputSchema (schema ["target"] {:target (text-arg "Words of a window's title or class, or X,Y on the screen." 200)})}
   {:name "type"
    :description (str "Types text into the focused window." control-note)
    :inputSchema (schema ["text"] {:text (text-arg "Characters of a US keyboard, without newlines." 2000)})}
   {:name "press"
    :description (str "Presses one key or chord in the focused window." control-note)
    :inputSchema (schema ["chord"] {:chord (text-arg "For example ctrl+s, or enter." 40)})}
   {:name "screenshot"
    :description "A PNG of the focused window. Works only when the person has turned screenshots on."
    :inputSchema (schema [] {})}])

(defn invalid-arguments
  "Why ARGS do not fit INPUT-SCHEMA, or nil. Covers what `tools` uses of JSON
  Schema: an object of bounded strings."
  [{:keys [properties required]} args]
  (if-not (map? args)
    "arguments must be an object"
    (or (some #(when-not (contains? args %) (str "missing argument " %)) required)
        (some (fn [[k v]]
                (let [{:keys [minLength maxLength] :as property} (get properties (keyword k))]
                  (cond
                    (nil? property) "unknown argument"
                    (not (string? v)) (str k " must be a string")
                    (not (<= minLength (count v) maxLength)) (str k " must have " minLength " to " maxLength " characters"))))
              args))))

(defn- run-tool [{:keys [port env]} tool args]
  (let [task (subs (str (random-uuid)) 0 8)
        port (update (port task) :locate (fn [locate] (fn [prompt obs] (locate prompt (update obs :elements #(mapv mask %))))))]
    (case tool
      "look" (look port args)
      "annotate" (broker/annotate! port (get args "prompt") {})
      "clear" (broker/clear! port)
      "click" (control! port task (only-step (str "click " (get args "target"))))
      "type" (let [text (get args "text")]
               (control! port task {:do :type :text text
                                    :keys (or (keys/text text) (invalid! "text has a character no key here types"))}))
      "press" (control! port task (only-step (str "press " (get args "chord"))))
      "screenshot" (screenshot port env))))

(defn- content [{:keys [env]} {:keys [png status] :as result}]
  (if png
    {:content [{:type "image" :data (.encodeToString (Base64/getEncoder) png) :mimeType "image/png"}] :isError false}
    (let [secrets (redact/env-secrets env)]
      {:content [{:type "text"
                  :text (json/generate-string (walk/postwalk #(if (string? %) (redact/scrub secrets %) %) result))}]
       :isError (contains? #{:refused :failed :unsupported :nothing-found} status)})))

(defn- log! [& words] (binding [*out* *err*] (println (str/join " " (cons "spejare-mcp:" words)))))

(defn- call-tool [ctx params]
  (let [{tool "name" args "arguments"} (when (map? params) params)
        {:keys [inputSchema]} (or (some #(when (= tool (:name %)) %) tools) (invalid! "unknown tool"))
        args (if (nil? args) {} args)]
    (some-> (invalid-arguments inputSchema args) invalid!)
    (let [result (try (run-tool ctx tool args)
                      (catch Exception e
                        (if (:rpc (ex-data e)) (throw e) {:status :failed :reason (ex-message e)})))]
      (log! tool (name (:status result :done)) (some-> (:refusal result) name))
      (content ctx result))))

(def protocol-versions
  "Newest first. 2025-03-26 is left out: it alone requires batches."
  ["2025-11-25" "2025-06-18" "2024-11-05"])

(defn- run-method [ctx method params]
  (case method
    "initialize" (let [asked (when (map? params) (get params "protocolVersion"))]
                   {:protocolVersion (or (some #{asked} protocol-versions) (first protocol-versions))
                    :capabilities {:tools {}}
                    :serverInfo {:name "spejare" :version "1"}})
    "ping" {}
    "tools/list" {:tools tools}
    "tools/call" (call-tool ctx params)
    (throw (ex-info "method not found" {:rpc -32601}))))

(defn answer
  "The response to one LINE, or nil when it wants none: a notification, or a
  response, as this server asks nothing."
  [ctx line]
  (let [message (try (json/parse-string line) (catch Exception _ ::garbled))
        {:strs [jsonrpc method params id]} (when (map? message) message)
        reply (fn [id k v] {:jsonrpc "2.0" :id id k v})
        good-id (when (or (string? id) (integer? id)) id)]
    (cond
      (= ::garbled message) (reply nil :error {:code -32700 :message "parse error"})
      (and (map? message) (not (contains? message "method"))
           (or (contains? message "result") (contains? message "error"))) nil
      (or (not= "2.0" jsonrpc) (not (string? method)) (and (contains? message "id") (nil? good-id)))
      (reply good-id :error {:code -32600 :message "invalid request"})
      (nil? good-id) nil
      :else (try (reply id :result (run-method ctx method params))
                 (catch Exception e
                   (let [code (:rpc (ex-data e))]
                     (when-not code (log! "internal error in" method))
                     (reply id :error {:code (or code -32603) :message (if code (ex-message e) "internal error")})))))))

(defn serve
  "Answers the lines of IN on OUT until IN ends, one at a time."
  [ctx ^java.io.BufferedReader in ^java.io.Writer out]
  (loop []
    (when-let [line (.readLine in)]
      (when-not (str/blank? line)
        ;; A stray print from a tool would corrupt the protocol.
        (when-let [response (binding [*out* *err*] (answer ctx line))]
          (.write out (str (json/generate-string response) "\n"))
          (.flush out)))
      (recur))))

(defn- locate-tiers
  "TIERS as a locate may use them: with no pixel-reading tier when PRIVATE."
  [tiers private]
  (cond-> tiers private (dissoc :vlm :local-vlm :ocr)))

(defn- live-port
  "Real segel and biogate for TASK. The CLI's --allow-test-cap has no
  counterpart here: an agent must not be able to approve itself."
  [env task]
  (let [socket (or (not-empty (get env "SEGEL_SOCKET")) "/tmp/segel.sock")
        tiers0 (perceive/config env)
        observe! #(segel/observe socket (:secrets tiers0))
        tiers (assoc tiers0 :observe! observe!)]
    {:observe! observe!
     :second-opinion (when (:local-vlm tiers) #(perceive/second-opinion tiers %))
     :locate (fn [prompt obs]
               ;; The vision tier sends a picture of the focused window, or of the whole output.
               (let [region (focused-region obs)
                     private (or (nil? region) (shows-private? obs region))]
                 (perceive/locate (locate-tiers tiers private) prompt obs nil)))
     :annotate! #(segel/set-annotations! socket %)
     :clear! #(segel/clear-annotations! socket)
     :arm! #(segel/arm-agent-seat! socket %)
     :disarm! #(segel/disarm-agent-seat! socket)
     :act! #(segel/act! socket %1 %2)
     :approve! #(biogate/approve! biogate/socket %1 %2)
     :capture! perceive/grim
     :now-ms #(quot (System/nanoTime) 1000000)
     :pause! #(Thread/sleep 30)
     :audit! #(facts/audit! task %1 %2)}))

(defn -main [& _]
  (let [env (into {} (System/getenv))]
    (try (serve {:env env :port #(live-port env %)} (java.io.BufferedReader. *in*) *out*)
         (finally (gate/close!)))
    (shutdown-agents)))
