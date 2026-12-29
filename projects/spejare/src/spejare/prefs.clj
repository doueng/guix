(ns spejare.prefs
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def defaults
  {:speed :default
   :preview-ms nil
   :approval :smart
   :privacy :hybrid
   :planner-model "anthropic/claude-sonnet-4"
   :planner-endpoint "https://openrouter.ai/api/v1/chat/completions"
   :custom-instructions nil
   :max-steps 25
   :max-reconciles 3
   :guide-poll-ms 250
   :guide-timeout-ms 45000
   :speak? true})

(def valid-speeds #{:default :fastest})
(def valid-approvals #{:guide :per-step :smart :dry-run})
(def valid-privacies #{:hybrid :local-only})

(defn prefs-path
  [env]
  (or (not-empty (get env "SPEJARE_PREFS"))
      (when-let [cfg (not-empty (get env "XDG_CONFIG_HOME"))]
        (str (fs/path cfg "spejare" "prefs.edn")))
      (when-let [home (not-empty (get env "HOME"))]
        (str (fs/path home ".config" "spejare" "prefs.edn")))))

(defn- parse-kw [s allowed]
  (when-let [k (some-> s not-empty str/trim str/lower-case keyword)]
    (when (contains? allowed k) k)))

(defn- parse-pos-int [s]
  (when-let [n (some-> s not-empty str/trim parse-long)]
    (when (pos? n) (long n))))

(defn- parse-nonneg-int [s]
  (when-let [n (some-> s not-empty str/trim parse-long)]
    (when-not (neg? n) (long n))))

(defn sanitize
  [m]
  (let [m (if (map? m) m {})]
    (cond-> defaults
      (contains? valid-speeds (:speed m)) (assoc :speed (:speed m))
      (and (integer? (:preview-ms m)) (not (neg? (:preview-ms m)))) (assoc :preview-ms (long (:preview-ms m)))
      (contains? valid-approvals (:approval m)) (assoc :approval (:approval m))
      (contains? valid-privacies (:privacy m)) (assoc :privacy (:privacy m))
      (not-empty (:planner-model m)) (assoc :planner-model (str (:planner-model m)))
      (not-empty (:planner-endpoint m)) (assoc :planner-endpoint (str (:planner-endpoint m)))
      (string? (:custom-instructions m)) (assoc :custom-instructions (not-empty (str/trim (:custom-instructions m))))
      (and (integer? (:max-steps m)) (pos? (:max-steps m))) (assoc :max-steps (min 100 (long (:max-steps m))))
      (and (integer? (:max-reconciles m)) (pos? (:max-reconciles m))) (assoc :max-reconciles (min 10 (long (:max-reconciles m))))
      (boolean? (:speak? m)) (assoc :speak? (:speak? m)))))

(defn load-prefs
  ([env] (load-prefs env {}))
  ([env overrides]
   (let [path (prefs-path env)
         from-file (when (and path (fs/regular-file? path) (fs/readable? path))
                     (try (edn/read-string (slurp path)) (catch Exception _ nil)))
         base (sanitize from-file)
         from-env (cond-> base
                    (parse-kw (get env "SPEJARE_SPEED") valid-speeds)
                    (assoc :speed (parse-kw (get env "SPEJARE_SPEED") valid-speeds))
                    (some? (parse-nonneg-int (get env "SPEJARE_PREVIEW_MS")))
                    (assoc :preview-ms (parse-nonneg-int (get env "SPEJARE_PREVIEW_MS")))
                    (parse-kw (get env "SPEJARE_APPROVAL") valid-approvals)
                    (assoc :approval (parse-kw (get env "SPEJARE_APPROVAL") valid-approvals))
                    (parse-kw (get env "SPEJARE_PRIVACY") valid-privacies)
                    (assoc :privacy (parse-kw (get env "SPEJARE_PRIVACY") valid-privacies))
                    (not-empty (get env "SPEJARE_PLANNER_MODEL"))
                    (assoc :planner-model (str/trim (get env "SPEJARE_PLANNER_MODEL")))
                    (not-empty (get env "SPEJARE_PLANNER_URL"))
                    (assoc :planner-endpoint (str/trim (get env "SPEJARE_PLANNER_URL")))
                    (parse-pos-int (get env "SPEJARE_MAX_STEPS"))
                    (assoc :max-steps (min 100 (parse-pos-int (get env "SPEJARE_MAX_STEPS"))))
                    (= "0" (get env "SPEJARE_SPEAK"))
                    (assoc :speak? false))]
     (sanitize (merge from-env (into {} (remove (comp nil? val) overrides)))))))

(defn effective-preview-ms
  [{:keys [speed preview-ms]} mode]
  (cond
    (= mode :caged-background) 0
    (some? preview-ms) preview-ms
    (= speed :fastest) 0
    :else 150))
