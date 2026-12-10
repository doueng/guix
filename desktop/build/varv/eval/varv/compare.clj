(ns varv.compare
  (:require [varv.sysenv :as sysenv]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.runs :as runs]
            [varv.tasks :as tasks]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.util.concurrent LinkedBlockingQueue TimeUnit]))

(def root (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def desktop (str (fs/parent (fs/parent root))))
;; SCI codemode lives in its own checkout (T355).
(def pi-sci (or (sysenv/getenv "PI_SCI_DIR") (str (fs/home) "/projects/pi-sci")))
(def default-model "deepseek/deepseek-v4.1-flash")
(def model (or (sysenv/getenv "VARV_EVAL_MODEL") default-model))

(def codemode-settings {:defaultTools ["+codemode"] :codemode {:mode "only"}})

(def profiles
  "Each profile speaks one protocol, :pi (RPC) or :varv (ACP). Pi profiles list their tools,
  extensions, appended system prompts and settings. varv profiles name their init file or the
  environment variable that points at one."
  {:pi {:engine :pi :tools "read,bash,edit,write"}
   :pi-codemode {:engine :pi :tools "read,bash,edit,write,codemode"
                 :extensions ["builtin:codemode"] :settings codemode-settings}
   :pi-sci {:engine :pi
            :extensions [(str (fs/path desktop "pi/agent/extensions/sci-codemode/index.ts"))]
            :append-system-prompt [(str (fs/path desktop "pi/agent/AGENTS.md"))]
            :settings (assoc codemode-settings :extensions ["-builtin:codemode"])}
   :varv {:engine :varv :init (str (fs/path desktop "configs/varv/init.clj")) :effort "none"}
   :varv-baseline {:engine :varv :init-env "VARV_EVAL_BASELINE_INIT" :effort "none"}
   :varv-claude {:engine :varv :init (str (fs/path desktop "configs/varv/init.clj")) :claude true}})

(def claude-model (or (sysenv/getenv "VARV_EVAL_CLAUDE_MODEL") "claude-opus-5-5"))

(defn thinking
  "What a profile's reasoning is set to: Pi runs --thinking off, which reaches OpenRouter as effort none."
  [{:keys [engine effort claude]}]
  (cond (= :pi engine) "none" claude "production effort through Claude Code" :else effort))

(def default-profiles [:pi :pi-sci :varv])

(defn varv? [profile] (= :varv (get-in profiles [profile :engine])))

(defn pi-args
  "Pi RPC command line for a profile. A script selects the fixture provider."
  [{:keys [tools extensions append-system-prompt]} model-id script]
  (-> ["pi" "--mode" "rpc" "--offline" "--no-session"
       "--no-extensions" "--no-mcp" "--no-skills" "--no-context-files"
       "--no-prompt-templates" "--no-themes" "--no-approve"
       "--provider" (if script "varv-eval" "openrouter")
       "--model" (if script "script" model-id) "--thinking" "off"]
      (into (when script ["--extension" (str (fs/path root "eval/fixture-provider.ts"))]))
      (into (mapcat #(vector "--extension" %) extensions))
      (into (mapcat #(vector "--append-system-prompt" %) append-system-prompt))
      (into (when tools ["--tools" tools]))))

(defn fingerprint []
  (into (sorted-map)
        (for [path (concat (fs/glob (fs/path root "src") "**.clj")
                           (fs/glob (fs/path root "eval") "**.clj")
                           (fs/glob (fs/path pi-sci "src") "**.ts")
                           [(fs/path root "bb.edn")
                            (fs/path desktop "configs/varv/init.clj")
                            (fs/path desktop "pi/agent/AGENTS.md")
                            (fs/path desktop "pi/agent/extensions/sci-codemode/index.ts")
                            (fs/path pi-sci "dist/sci.js")]
                           (when-let [baseline (sysenv/getenv "VARV_EVAL_BASELINE_INIT")] [baseline]))
              :when (fs/regular-file? path)]
          [(str path)
           (format "%064x" (java.math.BigInteger.
                            1 (.digest (java.security.MessageDigest/getInstance "SHA-256")
                                       (.getBytes (slurp (str path)) "UTF-8"))))])))

(defn json! [path value]
  (spit (str path) (str (json/generate-string value {:pretty true}) "\n")))

(defn start! [profile dir ws model-id & [script]]
  (let [agent (str (fs/path dir "agent"))
        init (str (fs/path dir "init.clj"))
        _ (fs/create-dirs agent)
        _ (doseq [file ["auth.json" "models.json" "models-store.json"]
                  :let [source (fs/expand-home (str "~/.pi/agent/" file))]
                  :when (fs/exists? source)]
            (fs/create-sym-link (fs/path agent file) source))
        spec (profiles profile)
        _ (json! (fs/path agent "settings.json") (merge {:quietStartup true} (:settings spec)))
        init-source (or (:init spec)
                        (some-> (:init-env spec) sysenv/getenv)
                        (when (varv? profile)
                          (throw (ex-info (str profile " requires " (:init-env spec)) {}))))
        _ (when init-source
            (spit init (str (slurp init-source)
                            "\n(ns varv.env) (defn skills [] [])"
                            (when-let [e (:effort spec)]
                              (str " (let [m manifest] (defn manifest [] (assoc (m) :effort " (pr-str e) ")))"))
                            " (ns user)\n")))
        _ (when script
            (spit (str (fs/path dir "script.edn")) (pr-str script))
            (json! (fs/path dir "script.json") script))
        args (if (varv? profile)
               ["snabb" "--config" (str (fs/path root "bb.edn")) "-m" "varv.main" "acp"]
               (pi-args spec model-id script))
        proc (apply p/process {:dir ws :err :append :err-file (fs/file dir "stderr.log")
                               :extra-env {"PI_CODING_AGENT_DIR" (if (:claude spec) (str (fs/path (fs/home) ".pi" "agent")) agent) "PI_TELEMETRY" "0"
                                           "XDG_DATA_HOME" (str (fs/path dir "data"))
                                           "VARV_EVAL_SCRIPT" (str (fs/path dir "script.json"))
                                           "VARV_INIT" init "VARV_MODEL" (cond script (str "script/" (fs/path dir "script.edn"))
                                                                          (:claude spec) (str "claude/" claude-model)
                                                                          :else (str "openrouter/" model-id))}} args)
        q (LinkedBlockingQueue.)
        events (atom [])
        writer (io/writer (:in proc))
        c {:profile profile :dir dir :ws ws :proc proc :queue q :events events :writer writer :ids (atom 0)}]
    (future
      (try
        (doseq [line (line-seq (io/reader (:out proc)))]
          (spit (str (fs/path dir "events.jsonl")) (str line "\n") :append true)
          (let [event (try (json/parse-string line true)
                           (catch Exception _ {:invalid-json line}))]
            (swap! events conj event)
            (.put q event)))
        (catch Exception e (.put q {:reader-error (ex-message e)}))
        (finally (.put q {:eof true}))))
    c))

(defn send! [c message]
  (let [id (str (swap! (:ids c) inc))]
    (locking (:writer c)
      (.write (:writer c) (str (json/generate-string (assoc message :id id)) "\n"))
      (.flush (:writer c)))
    id))

(defn wait! [c pred seconds]
  (let [deadline (+ (System/nanoTime) (* seconds 1000000000))]
    (loop []
      (let [remaining (- deadline (System/nanoTime))
            event (when (pos? remaining)
                    (.poll (:queue c) (max 1 (quot remaining 1000000)) TimeUnit/MILLISECONDS))]
        (when (or (nil? event) (:eof event) (:reader-error event) (:invalid-json event))
          (throw (ex-info "Protocol ended, timed out or emitted invalid JSON"
                          {:last event :dir (:dir c)})))
        (if (pred event) event (recur))))))

(defn rpc! [c message]
  (let [id (send! c message)
        response (wait! c #(= id (:id %)) 30)]
    (when (or (:error response) (= false (:success response)))
      (throw (ex-info "Protocol command failed" {:response response})))
    response))

(defn initialize! [c]
  (if (varv? (:profile c))
    (do (rpc! c {:jsonrpc "2.0" :method "initialize" :params {:protocolVersion 1}})
        (get-in (rpc! c {:jsonrpc "2.0" :method "session/new"
                         :params {:cwd (:ws c) :mcpServers []}}) [:result :sessionId]))
    (do (rpc! c {:type "get_state"}) nil)))

(defn prompt! [c sid text seconds]
  (if (varv? (:profile c))
    (let [id (send! c {:jsonrpc "2.0" :method "session/prompt"
                       :params {:sessionId sid :prompt [{:type "text" :text text}]}})
          response (wait! c #(= id (:id %)) seconds)]
      (when (or (:error response) (not= "end_turn" (get-in response [:result :stopReason])))
        (throw (ex-info "ACP prompt failed or was cancelled" {:response response})))
      response)
    (let [id (send! c {:type "prompt" :message text})
          response (wait! c #(= id (:id %)) seconds)]
      (when-not (:success response) (throw (ex-info "Pi rejected prompt" {:response response})))
      (when-not (= "handled" (get-in response [:data :disposition]))
        (let [settled (wait! c #(= "agent_settled" (:type %)) seconds)]
          (when (:aborted settled) (throw (ex-info "Pi prompt was aborted" {:event settled}))))))))

(defn stop! [c]
  (try (.close (:writer c)) (catch Exception _))
  (when (= ::timeout (deref (:proc c) 5000 ::timeout))
    (p/destroy-tree (:proc c)))
  (deref (:proc c) 5000 nil))

(defn price
  "MODEL-ID's dollars per million tokens from Pi's OpenRouter catalog, as {:input :output :cacheRead :cacheWrite}."
  [model-id]
  (let [{:keys [out]} (p/shell {:in "{\"id\":\"1\",\"type\":\"get_state\"}\n" :out :string :err :string
                                :continue true :timeout 60000 :extra-env {"PI_TELEMETRY" "0"}}
                               "pi" "--mode" "rpc" "--offline" "--no-session" "--no-extensions" "--no-mcp"
                               "--provider" "openrouter" "--model" model-id)]
    (some #(get-in (try (json/parse-string % true) (catch Exception _ nil)) [:data :model :cost])
          (str/split-lines out))))

(defn list-cost
  "Dollars for TOKENS {:uncached :cache-read :cache-write :output} at PRICE, per million tokens."
  [price {:keys [uncached cache-read cache-write output]}]
  (when price
    (/ (+ (* uncached (:input price 0)) (* cache-read (:cacheRead price 0))
          (* cache-write (:cacheWrite price 0)) (* output (:output price 0)))
       1e6)))

(defn pi-tokens
  "Token totals from Pi's assistant message_end usages, whose input excludes cache reads and writes."
  [events]
  (let [us (keep #(when (and (= "message_end" (:type %)) (= "assistant" (get-in % [:message :role])))
                    (get-in % [:message :usage])) events)
        sum #(reduce + 0 (keep % us))]
    {:uncached (sum :input) :cache-read (sum :cacheRead) :cache-write (sum :cacheWrite) :output (sum :output)}))

(defn varv-tokens
  "Token totals from varv's llm runs, whose input counts the whole prompt including cached and written tokens."
  [runs]
  (let [us (keep #(when (= "llm" (:kind %)) (:usage %)) runs)
        sum #(reduce + 0 (keep % us))]
    {:uncached (- (sum :input) (sum :cached) (sum :written)) :cache-read (sum :cached)
     :cache-write (sum :written) :output (sum :output)}))

(defn metrics [profile events]
  (if (varv? profile)
    (let [updates (keep #(get-in % [:params :update]) events)]
      {:calls (count (filter #(= "tool_call" (:sessionUpdate %)) updates))
       :tool-errors (count (filter #(and (= "tool_call_update" (:sessionUpdate %)) (= "failed" (:status %))) updates))
       :reported-cost (last (keep #(get-in % [:cost :amount]) updates))
       :provider-errors (vec (keep :error events))})
    (let [messages (keep #(when (and (= "message_end" (:type %)) (= "assistant" (get-in % [:message :role]))) (:message %)) events)]
      {:calls (count (filter #(and (= "tool_execution_start" (:type %)) (nil? (:parentToolCallId %))) events))
       :tool-errors (count (filter #(and (= "tool_execution_end" (:type %)) (:isError %) (nil? (:parentToolCallId %))) events))
       :reported-cost (reduce + 0 (keep #(get-in % [:usage :cost :total]) messages))
       :provider-errors (mapv :errorMessage (filter #(= "error" (:stopReason %)) messages))})))

(defn trial! [out profile task repetition model-id price]
  (let [dir (str (fs/path out (str (:id task) "__" repetition "__" (name profile))))
        ws (str (fs/path dir "ws"))]
    (fs/create-dirs ws)
    (tasks/write-files! ws (:files task))
    (let [c (start! profile dir ws model-id)
          outcome (try
                    (let [sid (initialize! c)]
                      (doseq [text (or (:prompts task) [(:prompt task)])]
                        (prompt! c sid text (or (:deadline task) 120)))
                      {:protocol :completed})
                    (catch Exception e {:protocol :error :error (ex-message e) :detail (ex-data e)})
                    (finally (stop! c)))
          grade (try (tasks/grade task ws)
                     (catch Exception e {:passed false :grader-error (ex-message e)}))
          tokens (if (varv? profile)
                   (varv-tokens (mapcat #(runs/load-runs (str %)) (fs/glob (fs/path dir "data" "varv" "conversations") "*")))
                   (pi-tokens @(:events c)))
          telemetry (assoc (metrics profile @(:events c)) :tokens tokens :list-cost (list-cost price tokens))
          record (merge {:task (:id task) :profile profile :repetition repetition :model model-id :dir dir
                         :grade grade} outcome telemetry
                        {:passed (and (:passed grade) (= :completed (:protocol outcome))
                                      (empty? (:provider-errors telemetry)))})]
      (json! (fs/path dir "result.json") record)
      (spit (str (fs/path out "results.jsonl")) (str (json/generate-string record) "\n") :append true)
      (println (if (:passed record) "PASS" "FAIL") (:id task) (name profile) repetition
               "calls" (:calls record) "errors" (:tool-errors record))
      (flush)
      record)))

(defn -main [& [out attempts selected]]
  (let [out (str (fs/absolutize (or out (str (fs/create-temp-dir {:prefix "varv-compare"})))))
        attempts (parse-long (or attempts "3"))
        selected (if selected (mapv keyword (str/split selected #",")) default-profiles)
        tasks (tasks/selected-tasks)
        price (price model)
        sources (fingerprint)]
    (when-not (pos-int? attempts)
      (throw (ex-info "Repetitions must be a positive integer" {:attempts attempts})))
    (when-not (and (seq selected) (= (count selected) (count (distinct selected)))
                   (every? profiles selected))
      (throw (ex-info "Unknown or duplicated evaluation profiles" {:profiles selected})))
    (doseq [p selected :let [env (get-in profiles [p :init-env])] :when env]
      (when-not (some-> (sysenv/getenv env) fs/regular-file?)
        (throw (ex-info (str p " needs a readable " env " file") {}))))
    (tasks/verify-graders!)
    (fs/create-dirs out)
    (when (fs/exists? (fs/path out "results.jsonl"))
      (throw (ex-info "Refusing to append a new evaluation to existing results" {:out out})))
    (json! (fs/path out "manifest.json")
           {:pi-version (str/trim (:out @(p/process {:out :string} "pi" "--version")))
            :model model :claude-model (when (some #(:claude (profiles %)) selected) claude-model)
            :price price :price-source "Pi's OpenRouter catalog, dollars per million tokens; list-cost uses it for every profile"
            :thinking (into {} (for [p selected] [p (thinking (profiles p))]))
            :profiles selected :attempts attempts :task-ids (mapv :id tasks)
            :fixture-source "eval/varv/tasks.clj, four tasks adapted from pi-sci's eval/tasks.mjs"
            :sources sources
            :varv-init "production init with skills and poteto disabled"
            :baseline-init (sysenv/getenv "VARV_EVAL_BASELINE_INIT")
            :pi-sci "production SCI extension and AGENTS guidance; other extensions disabled"
            :timing "not a performance benchmark"})
    (let [records (doall
                   (for [repetition (range 1 (inc attempts))
                         [i task] (map-indexed vector tasks)
                         :let [shift (mod (+ repetition i) (count selected))]
                         profile (concat (drop shift selected) (take shift selected))]
                     (trial! out profile task repetition model price)))]
      (json! (fs/path out "summary.json")
             (into {} (for [[profile trials] (group-by :profile records)]
                        [profile {:passed (count (filter :passed trials)) :total (count trials)
                                  :calls (reduce + (map :calls trials))
                                  :tool-errors (reduce + (map :tool-errors trials))
                                  :list-cost (reduce + 0 (keep :list-cost trials))}])))
      (let [after (fingerprint)
            stable (= sources after)]
        (json! (fs/path out "source-stability.json") {:stable stable :before sources :after after})
        (when-not stable (throw (ex-info "Sources changed during the evaluation" {:out out}))))
      (println "Artifacts:" out))
    (shutdown-agents)))
