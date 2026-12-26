#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs])
(def root (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." ".."))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[clojure.test :refer [deftest is run-tests]]
         '[clojure.test.check :as tc]
         '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop]
         '[tailscale-acl :as ts])

(def builder-allowed-ports #{22 443 2222 8080 8443 9090 9092 10000})
(def burst-allowed-ports #{22 2222})

(def gen-principal
  (gen/elements ["autogroup:member" "tag:personal" "tag:builder" "tag:burst-worker" "tag:unknown"]))

(def gen-port
  (gen/one-of
   [(gen/elements (vec (concat builder-allowed-ports [80 8081 8082 8444 8445 8446 8766 8787 8790 8791 5432])))
    (gen/choose 1 65535)]))

(deftest asymmetric-zero-trust-matrix-pbt
  (let [spec (ts/read-spec root ts/default-spec-path)
        policy (ts/compile-policy spec)
        reached (atom #{})
        prop (prop/for-all [src gen-principal
                            dst gen-principal
                            port gen-port]
               (let [verdict (ts/evaluate-acl policy src dst port)
                     expected (cond
                                (not (contains? ts/personal-principals src))
                                :deny

                                (contains? ts/personal-principals dst)
                                :accept

                                (= "tag:builder" dst)
                                (if (contains? builder-allowed-ports port) :accept :deny)

                                (= "tag:burst-worker" dst)
                                (if (contains? burst-allowed-ports port) :accept :deny)

                                :else
                                :deny)
                     branch (cond
                              (and (contains? ts/personal-principals src) (contains? ts/personal-principals dst))
                              :personal->personal-allow

                              (and (contains? ts/personal-principals src) (= "tag:builder" dst))
                              (if (= verdict :accept) :personal->builder-allow :personal->builder-deny)

                              (and (contains? ts/personal-principals src) (= "tag:burst-worker" dst))
                              (if (= verdict :accept) :personal->burst-allow :personal->burst-deny)

                              (and (= "tag:builder" src) (contains? ts/personal-principals dst))
                              :builder->personal-deny

                              (and (= "tag:builder" src) (= "tag:builder" dst))
                              :builder->builder-deny

                              (and (= "tag:builder" src) (= "tag:burst-worker" dst))
                              :builder->burst-deny

                              (and (= "tag:burst-worker" src) (contains? ts/personal-principals dst))
                              :burst->personal-deny

                              (and (= "tag:burst-worker" src) (= "tag:builder" dst))
                              :burst->builder-deny

                              (and (= "tag:burst-worker" src) (= "tag:burst-worker" dst))
                              :burst->burst-deny

                              :else :other)]
                 (swap! reached conj branch)
                 (= verdict expected)))
        seed (or (some-> (System/getenv "PROP_SEED") parse-long) 20261225)
        res (tc/quick-check 500 prop :seed seed)]
    (is (:pass? res) (pr-str (select-keys res [:seed :shrunk])))
    (doseq [expected [:personal->personal-allow
                      :personal->builder-allow
                      :personal->builder-deny
                      :personal->burst-allow
                      :personal->burst-deny
                      :builder->personal-deny
                      :builder->builder-deny
                      :builder->burst-deny
                      :burst->personal-deny
                      :burst->builder-deny
                      :burst->burst-deny]]
      (is (contains? @reached expected)
          (str "expected PBT to reach " expected ", saw: " @reached)))))

(def gen-device-tags
  (gen/vector (gen/elements ["tag:personal" "tag:builder" "tag:burst-worker"]) 0 2))

(def gen-tailnet-scenario
  (gen/let [laptop-tags gen-device-tags
            phone-tags gen-device-tags
            laptop-no-exp gen/boolean
            phone-no-exp gen/boolean
            builder-present? gen/boolean
            builder-tags gen-device-tags
            builder-no-exp gen/boolean
            burst-present? gen/boolean
            burst-tags gen-device-tags]
    (cond-> [{:id "1" :hostname "asahi-guix" :dns-name "asahi-guix.tailbf68ad.ts.net."
              :tags (vec (distinct laptop-tags)) :key-expiry-disabled laptop-no-exp}
             {:id "2" :hostname "localhost" :dns-name "iphone183.tailbf68ad.ts.net."
              :tags (vec (distinct phone-tags)) :key-expiry-disabled phone-no-exp}]
      builder-present?
      (conj {:id "3" :hostname "guix-builder" :dns-name "guix-builder.tailbf68ad.ts.net."
             :tags (vec (distinct builder-tags)) :key-expiry-disabled builder-no-exp})
      burst-present?
      (conj {:id "4" :hostname "varv-burst-01" :dns-name "varv-burst-01.tailbf68ad.ts.net."
             :tags (vec (distinct burst-tags)) :key-expiry-disabled true}))))

(defn- simulate-apply-devices [devices ops]
  (let [tag-updates (into {} (for [op ops :when (= :set-device-tags (:op op))] [(:id op) (:to op)]))
        key-updates (into {} (for [op ops :when (= :set-device-key-expiry (:op op))] [(:id op) (:to op)]))]
    (mapv (fn [d]
            (cond-> d
              (contains? tag-updates (:id d)) (assoc :tags (get tag-updates (:id d)))
              (contains? key-updates (:id d)) (assoc :key-expiry-disabled (get key-updates (:id d)))))
          devices)))

(deftest device-tag-planner-convergence-and-safety-pbt
  (let [spec (ts/read-spec root ts/default-spec-path)
        reached (atom #{})
        prop (prop/for-all [devs gen-tailnet-scenario]
               (let [ops (vec (concat (ts/plan-device-tags spec devs)
                                      (ts/plan-device-keys spec devs)))
                     blocks (ts/blocking-errors ops)
                     actions (ts/actionable-ops ops)
                     after (simulate-apply-devices devs actions)
                     second-ops (vec (concat (ts/plan-device-tags spec after)
                                             (ts/plan-device-keys spec after)))
                     second-actions (ts/actionable-ops second-ops)
                     personal-has-server-tag?
                     (some (fn [d]
                             (and (#{"asahi-guix.tailbf68ad.ts.net." "iphone183.tailbf68ad.ts.net."} (:dns-name d))
                                  (some ts/server-tags (:tags d))))
                           devs)]
                 (doseq [op ops] (swap! reached conj (:op op)))
                 (and
                  ;; 1. Personal device carrying a server tag ALWAYS emits a blocking error.
                  (if personal-has-server-tag? (boolean (seq blocks)) (empty? blocks))
                  ;; 2. After applying actionable tag + key-expiry ops, a second plan has zero actionable ops.
                  (empty? second-actions)
                  ;; 3. Policy planning is idempotent on normalized compiled policy.
                  (empty? (ts/plan-policy (ts/compile-policy spec) (ts/compile-policy spec))))))
        seed (or (some-> (System/getenv "PROP_SEED") parse-long) 20261225)
        res (tc/quick-check 250 prop :seed seed)]
    (is (:pass? res) (pr-str (select-keys res [:seed :shrunk])))
    (doseq [expected [:set-device-tags :set-device-key-expiry :warn-missing-device :error-personal-has-server-tag]]
      (is (contains? @reached expected)
          (str "expected PBT to reach " expected ", saw: " @reached)))))

(deftest repo-tailscale-acl-matches-nftables-topology-and-tailnet-index
  (let [spec (ts/read-spec root ts/default-spec-path)
        nft (slurp (str (fs/path root "modules/engstrand/builder/nftables.conf")))
        topo (slurp (str (fs/path root "modules/engstrand/topology.scm")))
        tidx (slurp (str (fs/path root "modules/engstrand/features/tailnet-index.scm")))]
    (is (empty? (ts/check-sync-problems spec nft topo tidx)))
    ;; Drift detection: dropping builder port 9092 fails sync.
    (let [broken-ports (update-in spec [:acls 1 :dst] (fn [ds] (vec (remove #(= "tag:builder:9092" %) ds))))]
      (is (seq (ts/check-sync-problems broken-ports nft topo tidx))
          "detects missing nftables port 9092"))
    ;; Drift detection: granting tag:builder outbound access fails invariant check.
    (let [broken-zero-trust (update spec :acls conj {:action "accept" :src ["tag:builder"] :dst ["autogroup:member:443"]})]
      (is (seq (ts/verify-invariants broken-zero-trust))
          "rejects builder-to-personal initiation"))
    ;; Drift detection: wildcard src fails invariant check.
    (let [broken-wildcard (update spec :acls conj {:action "accept" :src ["*"] :dst ["*:*"]})]
      (is (seq (ts/verify-invariants broken-wildcard))
          "rejects default Tailscale wildcard rule"))
    ;; Wire tests must not use autogroup:* (Tailscale's live /acl/validate rejects it).
    (let [broken-wire-test (update spec :tests conj {:src "autogroup:member" :accept ["tag:builder:443"]})]
      (is (seq (ts/verify-invariants broken-wire-test))
          "rejects autogroup in wire tests"))
    ;; SSH check mode rejected (prevents periodic re-auth prompts).
    (let [broken-ssh-check (assoc-in spec [:ssh 0 :action] "check")]
      (is (seq (ts/verify-invariants broken-ssh-check))
          "rejects SSH check mode"))
    ;; Tailscale SSH is allowed non-root for personal -> builder/burst, denied for root and builder -> personal.
    (let [pol (ts/compile-policy spec)]
      (is (= :accept (ts/evaluate-ssh pol "autogroup:member" "tag:builder" "engstrand")))
      (is (= :accept (ts/evaluate-ssh pol "tag:personal" "tag:burst-worker" "engstrand")))
      (is (= :deny (ts/evaluate-ssh pol "autogroup:member" "tag:builder" "root")))
      (is (= :deny (ts/evaluate-ssh pol "tag:builder" "autogroup:member" "engstrand")))
      (is (= :deny (ts/evaluate-ssh pol "tag:burst-worker" "tag:builder" "engstrand"))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
