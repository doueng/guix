(ns tailscale-acl
  "Declarative asymmetric zero-trust Tailscale ACL compiler, evaluator, and
  reconciler over Tailscale API v2 and local `tailscale status --json`.

  Pure core (`compile-policy`, `evaluate-acl`, `verify-invariants`,
  `check-sync-problems`, `plan-policy`, `plan-device-tags`) is separated from
  the thin HTTP / CLI boundary so zero-trust invariants, convergence, and
  repo-sync checks are property-tested offline."
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.set :as set]
            [clojure.string :as str]))

(def default-spec-path "infra/tailscale-acl.edn")

(def server-tags #{"tag:builder" "tag:burst-worker"})
(def personal-principals #{"autogroup:member" "tag:personal"})
(def required-tags #{"tag:personal" "tag:builder" "tag:burst-worker"})

(defn read-spec [root path]
  (let [p (if (fs/absolute? path) (fs/path path) (fs/path root path))]
    (edn/read-string (slurp (str p)))))

;; --- Policy compilation ------------------------------------------------------

(defn compile-policy
  "Compile declarative EDN SPEC into a canonical Tailscale ACL policy map
  (string keys matching Tailscale's JSON/HuJSON policy schema)."
  [spec]
  (let [tag-owners (into (sorted-map)
                         (for [[k v] (:tag-owners spec)]
                           [k (vec (distinct v))]))
        acls (mapv (fn [r]
                     {"action" (or (:action r) "accept")
                      "src"    (vec (:src r))
                      "dst"    (vec (:dst r))})
                   (:acls spec))
        ssh (mapv (fn [r]
                    {"action" (or (:action r) "accept")
                     "src"    (vec (:src r))
                     "dst"    (vec (:dst r))
                     "users"  (vec (:users r))})
                  (:ssh spec))
        tests (mapv (fn [t]
                      (cond-> {"src" (:src t)}
                        (seq (:accept t)) (assoc "accept" (vec (:accept t)))
                        (seq (:deny t))   (assoc "deny" (vec (:deny t)))))
                    (:tests spec))]
    (cond-> {"tagOwners" tag-owners
             "acls"      acls}
      (seq ssh)   (assoc "ssh" ssh)
      (seq tests) (assoc "tests" tests))))

(defn render-json [policy]
  (str (json/generate-string policy {:pretty true}) "\n"))

;; --- Offline policy evaluator ------------------------------------------------

(defn parse-dst
  "Parse a Tailscale ACL dst entry like \"tag:builder:2222\", \"tag:builder:8080-8082\",
  or \"autogroup:member:*\" into {:target str :ports :all | #{int ...}}."
  [s]
  (let [idx (str/last-index-of s ":")]
    (when-not idx
      (throw (ex-info (str "Invalid ACL dst (missing :port): " s) {:dst s})))
    (let [target (subs s 0 idx)
          port-spec (subs s (inc idx))]
      {:target target
       :ports (if (= "*" port-spec)
                :all
                (into #{}
                      (mapcat (fn [part]
                                (if (str/includes? part "-")
                                  (let [[lo hi] (map parse-long (str/split part #"-" 2))]
                                    (when (or (nil? lo) (nil? hi) (> lo hi))
                                      (throw (ex-info (str "Invalid port range: " part) {:dst s})))
                                    (range lo (inc hi)))
                                  (let [n (parse-long part)]
                                    (when-not n
                                      (throw (ex-info (str "Invalid port: " part) {:dst s})))
                                    [n]))))
                      (str/split port-spec #",")))})))

(defn- principal-matches? [rule-principal query-principal]
  (or (= "*" rule-principal)
      (= rule-principal query-principal)))

(defn- port-matches? [ports-spec port]
  (or (= :all ports-spec)
      (contains? ports-spec port)))

(defn evaluate-acl
  "Evaluate compiled POLICY for a connection initiated by SRC to DST-TARGET on PORT.
  Returns :accept or :deny (Tailscale ACLs are default-deny, accept-only)."
  [policy src dst-target port]
  (if (some (fn [rule]
              (and (= "accept" (get rule "action"))
                   (some #(principal-matches? % src) (get rule "src"))
                   (some (fn [d]
                           (let [{:keys [target ports]} (parse-dst d)]
                             (and (principal-matches? target dst-target)
                                  (port-matches? ports port))))
                         (get rule "dst"))))
            (get policy "acls"))
    :accept
    :deny))

(defn evaluate-ssh
  "Evaluate compiled POLICY for Tailscale SSH from SRC to DST-TARGET as USER.
  Tailscale SSH requires both a matching `ssh` rule AND ACL port 22 access."
  [policy src dst-target user]
  (if (and (= :accept (evaluate-acl policy src dst-target 22))
           (some (fn [rule]
                   (and (= "accept" (get rule "action"))
                        (some #(principal-matches? % src) (get rule "src"))
                        (some #(principal-matches? % dst-target) (get rule "dst"))
                        (some #(= % user) (get rule "users"))))
                 (get policy "ssh")))
    :accept
    :deny))

(defn run-policy-tests
  "Execute POLICY's declared `tests` (plus optional EXTRA-TESTS from EDN `:offline-tests`)
  against `evaluate-acl`. Returns a vector of failure strings (empty when all pass)."
  ([policy] (run-policy-tests policy nil))
  ([policy extra-tests]
   (let [failures (transient [])
         wire-tests (for [t (get policy "tests")]
                      {:src (get t "src") :accept (get t "accept") :deny (get t "deny")})
         all-tests (concat wire-tests extra-tests)]
     (doseq [t all-tests
             :let [src (:src t)]]
       (doseq [entry (:accept t)
               :let [{:keys [target ports]} (parse-dst entry)]
               port (if (= :all ports) [443] ports)]
         (when-not (= :accept (evaluate-acl policy src target port))
           (conj! failures (format "test failed: expected %s -> %s:%d to be accepted" src target port))))
       (doseq [entry (:deny t)
               :let [{:keys [target ports]} (parse-dst entry)]
               port (if (= :all ports) [443] ports)]
         (when-not (= :deny (evaluate-acl policy src target port))
           (conj! failures (format "test failed: expected %s -> %s:%d to be denied" src target port)))))
     (persistent! failures))))

;; --- Zero-trust invariants & repo sync checks --------------------------------

(defn verify-invariants
  "Check asymmetric zero-trust security invariants on SPEC.
  Returns a vector of violation strings (empty when valid)."
  [spec]
  (let [policy (compile-policy spec)
        owners (get policy "tagOwners")
        problems (transient [])]
    ;; 1. Required tags declared and owned strictly by autogroup:admin.
    (doseq [tag (sort required-tags)]
      (let [o (get owners tag)]
        (cond
          (empty? o)
          (conj! problems (str "tagOwners missing required tag " tag))
          (not= ["autogroup:admin"] o)
          (conj! problems (str "tagOwners[" tag "] must be [\"autogroup:admin\"], got " (pr-str o))))))

    ;; 2. No wildcard src or server tag in any ACL src (zero server-initiated egress/lateral).
    (doseq [rule (get policy "acls")
            s (get rule "src")]
      (when (= "*" s)
        (conj! problems "ACL rule must not use wildcard src \"*\""))
      (when (contains? server-tags s)
        (conj! problems (str "ACL rule grants server tag " s " outbound initiation rights"))))

    ;; 3. No wildcard ports on server targets.
    (doseq [rule (get policy "acls")
            d (get rule "dst")
            :let [{:keys [target ports]} (parse-dst d)]]
      (when (and (contains? server-tags target) (= :all ports))
        (conj! problems (str "ACL rule grants wildcard port \"*\" to server target " target))))

    ;; 4. No server tag or wildcard in SSH src, and no interactive check mode.
    (doseq [rule (get policy "ssh")]
      (doseq [s (get rule "src")]
        (when (or (= "*" s) (contains? server-tags s))
          (conj! problems (str "SSH rule must not allow src " s))))
      (when (= "check" (get rule "action"))
        (conj! problems "SSH rule must use action \"accept\" (not \"check\") to avoid periodic re-auth")))

    ;; 5. Wire `tests` must not reference `autogroup:*` (Tailscale's /acl/validate rejects it).
    (doseq [t (get policy "tests")]
      (when (str/starts-with? (or (get t "src") "") "autogroup:")
        (conj! problems (str "wire test src must not use autogroup: " (get t "src"))))
      (doseq [entry (concat (get t "accept") (get t "deny"))
              :let [{:keys [target]} (parse-dst entry)]]
        (when (str/starts-with? target "autogroup:")
          (conj! problems (str "wire test target must not use autogroup: " entry)))))

    ;; 6. Every declared policy test (wire + offline) passes offline evaluation.
    (doseq [f (run-policy-tests policy (:offline-tests spec))]
      (conj! problems f))

    (persistent! problems)))

(defn- extract-nftables-tailscale-ports [nft-text]
  (->> (re-seq #"iifname\s+\"tailscale0\"\s+tcp\s+dport\s+\{([^}]+)\}\s+accept" nft-text)
       (mapcat (fn [[_ body]] (re-seq #"\d+" body)))
       (map parse-long)
       set))

(defn- extract-topology-tailnet [topo-text]
  (second (re-find #"\(define\s+%tailnet-domain\s+\"([^\"]+)\"\)" topo-text)))

(defn- extract-builder-tailnet-sites-ports [tailnet-index-text tailnet]
  (let [pat (re-pattern (str "https://guix-builder\\." (java.util.regex.Pattern/quote tailnet) "(?::(\\d+))?/"))]
    (->> (re-seq pat tailnet-index-text)
         (map (fn [[_ port]] (if port (parse-long port) 443)))
         set)))

(defn check-sync-problems
  "Verify infra/tailscale-acl.edn satisfies zero-trust invariants and stays in
  sync with topology.scm, modules/engstrand/builder/nftables.conf, and
  modules/engstrand/features/tailnet-index.scm."
  [spec nft-text topo-text tailnet-index-text]
  (let [policy (compile-policy spec)
        problems (transient (verify-invariants spec))
        topo-tailnet (extract-topology-tailnet topo-text)
        nft-ports (extract-nftables-tailscale-ports nft-text)
        site-ports (when (:tailnet spec)
                     (extract-builder-tailnet-sites-ports tailnet-index-text (:tailnet spec)))]
    (when (and topo-tailnet (not= topo-tailnet (:tailnet spec)))
      (conj! problems (str "tailscale-acl.edn :tailnet " (pr-str (:tailnet spec))
                           " differs from topology.scm %tailnet-domain " (pr-str topo-tailnet))))
    (doseq [p (sort nft-ports)]
      (when-not (= :accept (evaluate-acl policy "autogroup:member" "tag:builder" p))
        (conj! problems (str "nftables.conf admits tailscale0 tcp/" p
                             " on guix-builder, but tailscale-acl.edn denies autogroup:member -> tag:builder:" p))))
    (doseq [p (sort site-ports)]
      (when-not (= :accept (evaluate-acl policy "autogroup:member" "tag:builder" p))
        (conj! problems (str "tailnet-index.scm serves guix-builder port " p
                             ", but tailscale-acl.edn denies autogroup:member -> tag:builder:" p))))
    ;; Tailscale SSH is enabled on guix-builder (builder.scm tailscale set --ssh).
    (when-not (= :accept (evaluate-ssh policy "autogroup:member" "tag:builder" "engstrand"))
      (conj! problems "tailscale-acl.edn denies Tailscale SSH autogroup:member -> tag:builder as engstrand"))
    (persistent! problems)))

;; --- Planning & drift detection ----------------------------------------------

(defn normalize-policy
  "Canonicalize a Tailscale ACL policy map for equality comparison (ignores
  comments, key ordering, and ordering within tagOwners/tests)."
  [p]
  (let [tag-owners (into (sorted-map)
                         (for [[k v] (get p "tagOwners")]
                           [k (vec (sort (distinct v)))]))
        norm-acl (fn [r]
                   {"action" (get r "action" "accept")
                    "src"    (vec (sort (distinct (get r "src"))))
                    "dst"    (vec (sort (distinct (get r "dst"))))})
        norm-ssh (fn [r]
                   {"action" (get r "action" "accept")
                    "src"    (vec (sort (distinct (get r "src"))))
                    "dst"    (vec (sort (distinct (get r "dst"))))
                    "users"  (vec (sort (distinct (get r "users"))))})
        norm-test (fn [t]
                    (cond-> {"src" (get t "src")}
                      (seq (get t "accept")) (assoc "accept" (vec (sort (distinct (get t "accept")))))
                      (seq (get t "deny"))   (assoc "deny" (vec (sort (distinct (get t "deny")))))))]
    (cond-> {"tagOwners" tag-owners
             "acls"      (vec (sort-by pr-str (map norm-acl (get p "acls"))))}
      (seq (get p "ssh"))   (assoc "ssh" (vec (sort-by pr-str (map norm-ssh (get p "ssh")))))
      (seq (get p "tests")) (assoc "tests" (vec (sort-by pr-str (map norm-test (get p "tests"))))))))

(defn plan-policy
  "Compare compiled DESIRED policy against LIVE policy map.
  Returns a vector of ops (empty when in sync)."
  [desired-policy live-policy]
  (if (= (normalize-policy desired-policy) (normalize-policy live-policy))
    []
    [{:op :update-acl-policy
      :desired desired-policy
      :live live-policy}]))

(defn- short-hostname [dev]
  (let [dns (or (:dns-name dev) "")
        host (or (:hostname dev) "")]
    (if-not (str/blank? dns)
      (first (str/split (str/replace dns #"\.$" "") #"\."))
      host)))

(defn plan-device-tags
  "Audit LIVE-DEVICES against SPEC's :devices and :burst-device-prefix.
  LIVE-DEVICES entries: {:id str-or-nil :hostname str :dns-name str :tags [str ...]}."
  [spec live-devices]
  (let [by-short (into {} (map (juxt short-hostname identity)) live-devices)
        burst-prefix (:burst-device-prefix spec)
        ops (transient [])]
    (doseq [d (:devices spec)
            :let [live (get by-short (:name d))
                  live-tags (set (:tags live))]]
      (cond
        (nil? live)
        (conj! ops {:op :warn-missing-device :name (:name d) :role (:role d)})

        (= :personal (:role d))
        (let [bad-tags (set/intersection live-tags server-tags)]
          (when (seq bad-tags)
            (conj! ops {:op :error-personal-has-server-tag
                        :name (:name d) :id (:id live)
                        :tags (vec (sort live-tags))
                        :bad-tags (vec (sort bad-tags))})))

        (= :builder (:role d))
        (let [req (set (:required-tags d))]
          (when-not (= req live-tags)
            (conj! ops {:op :set-device-tags
                        :name (:name d) :id (:id live)
                        :from (vec (sort live-tags))
                        :to (vec (sort req))})))))
    ;; Also audit any live burst nodes matching burst-device-prefix.
    (when (seq burst-prefix)
      (doseq [live live-devices
              :let [sname (short-hostname live)
                    live-tags (set (:tags live))]
              :when (str/starts-with? sname burst-prefix)]
        (when-not (= #{"tag:burst-worker"} live-tags)
          (conj! ops {:op :set-device-tags
                      :name sname :id (:id live)
                      :from (vec (sort live-tags))
                      :to ["tag:burst-worker"]}))))
    (persistent! ops)))

(defn plan-device-keys
  "Audit key-expiry posture for LIVE-DEVICES against SPEC's :devices.
  Only emits ops when `:key-expiry-disabled` is known (non-nil, from Tailscale API v2)."
  [spec live-devices]
  (let [by-short (into {} (map (juxt short-hostname identity)) live-devices)
        ops (transient [])]
    (doseq [d (:devices spec)
            :when (some? (:key-expiry-disabled d))
            :let [live (get by-short (:name d))]
            :when (and live (some? (:key-expiry-disabled live)))]
      (let [desired (boolean (:key-expiry-disabled d))
            current (boolean (:key-expiry-disabled live))]
        (when (not= desired current)
          (conj! ops {:op :set-device-key-expiry
                      :name (:name d) :id (:id live)
                      :from current :to desired}))))
    (persistent! ops)))

(def blocking-ops #{:error-personal-has-server-tag})
(def warning-ops #{:warn-missing-device})

(defn actionable-ops [ops]
  (remove #(or (blocking-ops (:op %)) (warning-ops (:op %))) ops))

(defn blocking-errors [ops]
  (filter #(blocking-ops (:op %)) ops))

(defn format-op [op]
  (case (:op op)
    :update-acl-policy
    "~ acl-policy: update tailnet ACL policy to match infra/tailscale-acl.edn"
    :set-device-tags
    (format "~ device/%s: set tags %s -> %s" (:name op) (pr-str (:from op)) (pr-str (:to op)))
    :set-device-key-expiry
    (format "~ device/%s: set keyExpiryDisabled %s -> %s" (:name op) (:from op) (:to op))
    :warn-missing-device
    (format "! device/%s (%s): not seen in live tailnet" (:name op) (name (:role op)))
    :error-personal-has-server-tag
    (format "X device/%s: personal device carries server tag(s) %s" (:name op) (pr-str (:bad-tags op)))
    (pr-str op)))

;; --- Thin local & Tailscale API v2 boundary ----------------------------------

(defn read-api-key
  "Read Tailscale API key from TAILSCALE_API_KEY env var or key file.
  Returns nil when not configured (allows offline/local status mode)."
  []
  (or (some-> (System/getenv "TAILSCALE_API_KEY") str/trim not-empty)
      (some (fn [p]
              (when (fs/regular-file? p)
                (some-> (slurp (str p)) str/trim not-empty)))
            [(fs/path (fs/home) ".config/tailscale/api-key")
             (fs/path (fs/home) ".config/guix-builder/tailscale-api-key")])))

(defn require-api-key []
  (or (read-api-key)
      (throw (ex-info (str "TAILSCALE_API_KEY not set and neither ~/.config/tailscale/api-key "
                           "nor ~/.config/guix-builder/tailscale-api-key exists")
                      {}))))

(defn fetch-local-devices!
  "Read current tailnet device inventory from local `tailscale status --json`."
  []
  (let [{:keys [exit out err]} (p/sh {:continue true} "tailscale" "status" "--json")]
    (when-not (zero? exit)
      (throw (ex-info (str "tailscale status --json failed: " (str/trim err)) {:exit exit})))
    (let [data (json/parse-string out true)
          to-dev (fn [n]
                   {:id (:ID n)
                    :hostname (:HostName n)
                    :dns-name (:DNSName n)
                    :os (:OS n)
                    :online (:Online n)
                    :tags (vec (:Tags n))})]
      (into [(to-dev (:Self data))]
            (map to-dev (vals (:Peer data)))))))

(def ^:private api-base "https://api.tailscale.com/api/v2")

(defn- api-request! [token method path & [{:keys [body headers]}]]
  (let [url (str api-base path)
        resp (http/request
              (cond-> {:method method
                       :uri url
                       :headers (merge {"Authorization" (str "Bearer " token)
                                        "Accept" "application/json"}
                                       headers)
                       :throw false}
                body (assoc :body body)))]
    (when (>= (:status resp) 400)
      (throw (ex-info (format "Tailscale API %s %s failed (%d): %s"
                              (str/upper-case (name method)) path (:status resp) (:body resp))
                      {:status (:status resp) :body (:body resp)})))
    resp))

(defn fetch-live-policy!
  "Fetch current tailnet ACL policy and its ETag via Tailscale API v2."
  [token]
  (let [resp (api-request! token :get "/tailnet/-/acl")]
    {:policy (json/parse-string (:body resp))
     :etag (get-in resp [:headers "etag"])}))

(defn validate-policy!
  "Validate compiled POLICY remotely via Tailscale API v2 /acl/validate."
  [token policy]
  (let [resp (api-request! token :post "/tailnet/-/acl/validate"
                           {:body (render-json policy)
                            :headers {"Content-Type" "application/json"}})
        parsed (when-not (str/blank? (:body resp))
                 (json/parse-string (:body resp) true))]
    (if (and parsed (:message parsed))
      {:ok? false :message (:message parsed) :data (:data parsed)}
      {:ok? true})))

(defn apply-policy!
  "Apply compiled POLICY via Tailscale API v2 using ETag optimistic locking."
  [token policy etag]
  (api-request! token :post "/tailnet/-/acl"
                {:body (render-json policy)
                 :headers (cond-> {"Content-Type" "application/json"}
                            etag (assoc "If-Match" etag))})
  :ok)

(defn fetch-live-devices!
  "Fetch live tailnet devices via Tailscale API v2."
  [token]
  (let [resp (api-request! token :get "/tailnet/-/devices")
        data (json/parse-string (:body resp) true)]
    (mapv (fn [d]
            {:id (:id d)
             :hostname (:hostname d)
             :dns-name (:name d)
             :os (:os d)
             :tags (vec (:tags d))
             :key-expiry-disabled (boolean (:keyExpiryDisabled d))})
          (:devices data))))

(defn set-device-tags!
  "Update tags for a single device ID via Tailscale API v2."
  [token device-id tags]
  (api-request! token :post (str "/device/" device-id "/tags")
                {:body (json/generate-string {"tags" (vec tags)})
                 :headers {"Content-Type" "application/json"}})
  :ok)

(defn set-device-key-expiry!
  "Enable or disable key expiry for a single device ID via Tailscale API v2."
  [token device-id disabled?]
  (api-request! token :post (str "/device/" device-id "/key")
                {:body (json/generate-string {"keyExpiryDisabled" (boolean disabled?)})
                 :headers {"Content-Type" "application/json"}})
  :ok)
