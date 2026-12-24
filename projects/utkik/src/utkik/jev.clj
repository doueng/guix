(ns utkik.jev
  "TypeSafe Jev tier classifier for utkik: separates bounded small-project
  work (Claude Opus) from architectural/design work (Gemini Neon).
  Fails safe: any missing key, HTTP error, timeout or low confidence
  (< threshold, default 0.75) returns :confident false so the Z3 core
  routes ambiguous/big-repo work to Gemini Neon."
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def endpoint "https://api.typesafe.ai/v1/systemone")
(def model "jev-latest")
(def default-threshold 0.75)

(def tier-criteria
  {:big_design
   "Architectural change, new subsystem, cross-repo design, protocol or state-machine change, Malm invariant change, or open-ended design decision that needs a full design spec first."
   :small_project
   "Self-contained bug fix, bounded feature in one module, investigation, or small project that an implementer can execute directly without an architectural design phase."
   :trivial
   "Tiny mechanical tweak: typo, config flag, one-file doc/test edit, or quick read-only question suitable for a fast Sonnet :quick worker."})

(defn parse-inline-tags
  "Extracts explicit override flags from trigger TEXT:
  #design / #neon -> :explicit-design true;
  #small / #opus -> :explicit-small true;
  #quick / #sonnet -> :explicit-small true, :explicit-quick true.
  A longer word that starts like one (#design-system) is not a tag."
  [text]
  (let [s (str/lower-case (str text))
        quick? (boolean (re-find #"(^|\s)#(quick|sonnet)(?![\w-])" s))]
    {:explicit-design (boolean (re-find #"(^|\s)#(design|neon)(?![\w-])" s))
     :explicit-small (or quick? (boolean (re-find #"(^|\s)#(small|opus)(?![\w-])" s)))
     :explicit-quick quick?}))

(defn strip-inline-tags
  "TEXT without the override tags parse-inline-tags reads, for a title."
  [text]
  (-> (str text)
      (str/replace #"(?i)(^|\s)#(?:design|neon|small|opus|quick|sonnet)(?![\w-])[:,]?" "$1")
      (str/replace #"[ \t]+" " ")
      str/trim))

(defn api-key
  "Resolves the TypeSafe Jev key from TYPESAFE_API_KEY, ~/.env/jev, or
  ~/.pi/agent/auth.json (\"typesafe\" key). Returns nil when absent."
  []
  (or (not-empty (System/getenv "TYPESAFE_API_KEY"))
      (let [f (fs/path (System/getProperty "user.home") ".env" "jev")]
        (when (fs/regular-file? f) (not-empty (str/trim (slurp (str f))))))
      (let [auth (fs/path (System/getProperty "user.home") ".pi" "agent" "auth.json")]
        (when (fs/regular-file? auth)
          (try
            (let [m (json/parse-string (slurp (str auth)))]
              (or (get-in m ["typesafe" "key"]) (get-in m ["typesafe" "api_key"])))
            (catch Exception _ nil))))))

(defn interpret
  "Interprets a parsed TypeSafe systemone answer map against THRESHOLD into
  the boolean signals utkik.core/classify-tier consumes, plus :size (:trivial,
  :small or :big) for model/workflow tiering."
  [{:keys [choice probabilities confidence]} threshold]
  (let [kw (some-> choice keyword)
        small? (contains? #{:small_project :trivial} kw)
        p (if small?
            (double (+ (or (get probabilities :small_project) 0.0)
                       (or (get probabilities :trivial) 0.0)))
            (double (or (get probabilities kw) 0.0)))
        conf (double (or confidence 0.0))
        thresh (double (or threshold default-threshold))]
    {:available true
     :choice kw
     :size (case kw :trivial :trivial :small_project :small :big_design :big nil)
     :probability p
     :confidence conf
     :says-small small?
     :confident (and (contains? #{:big_design :small_project :trivial} kw) (>= p thresh))}))

(defn classify
  "Calls TypeSafe Jev on TEXT (with optional PROJECT context and THRESHOLD).
  Never throws: returns {:available false :says-small false :confident false
  :error str} when unconfigured or unreachable so the Z3 core fails safe."
  [text & {:keys [project threshold timeout-ms key] :or {threshold default-threshold timeout-ms 10000}}]
  (let [k (or key (api-key))
        prompt (if (str/blank? (str project))
                 (str text)
                 (str "[project: " project "] " text))]
    (if (str/blank? (str k))
      {:available false :says-small false :confident false :error "no TYPESAFE_API_KEY"}
      (try
        (let [{:keys [status body]}
              (http/post endpoint
                         {:headers {"Authorization" (str "Bearer " k)
                                    "Content-Type" "application/json"}
                          :body (json/generate-string
                                 {:model model
                                  :state {:task prompt}
                                  :questions {:task {:type "choice"
                                                     :instructions "Classify this task: big_design (needs an architectural design spec first), small_project (bounded bug fix/feature/investigation), or trivial (tiny one-file/config/doc tweak or quick question)?"
                                                     :criteria tier-criteria}}})
                          :throw false :timeout timeout-ms})]
          (if (not= 200 status)
            {:available false :says-small false :confident false :error (str "TypeSafe HTTP " status)}
            (let [ans (get-in (json/parse-string body true) [:answers :task])]
              (interpret ans threshold))))
        (catch Exception e
          {:available false :says-small false :confident false :error (ex-message e)})))))