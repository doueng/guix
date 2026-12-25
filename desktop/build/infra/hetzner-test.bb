#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs])
(def root (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." ".."))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[clojure.test :refer [deftest is run-tests]]
         '[clojure.test.check :as tc]
         '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop]
         '[hetzner-infra :as hi])

(def gen-name
  (gen/elements ["alpha" "beta" "gamma" "guix-builder"]))

(def gen-port
  (gen/elements ["41641" "2222" "8080" "443"]))

(def gen-rule
  (gen/let [proto (gen/elements ["udp" "tcp"])
            port gen-port
            ips (gen/not-empty (gen/vector (gen/elements ["0.0.0.0/0" "::/0" "10.0.0.0/8"]) 1 3))]
    {:direction "in" :protocol proto :port port :source-ips (vec (distinct ips))}))

(def gen-scenario
  "Generate arbitrary desired specs and drifted live Hetzner states, including
  unmanaged resources, break-glass firewall rules, missing protections, and
  both growable and shrink-attempted volumes."
  (gen/let [fw-rules (gen/vector gen-rule 1 3)
            extra-live-rules (gen/vector gen-rule 0 2)
            srv-present? gen/boolean
            srv-protected? gen/boolean
            srv-labeled? gen/boolean
            fw-present? gen/boolean
            fw-attached? gen/boolean
            vol-present? gen/boolean
            vol-live-size (gen/choose 20 80)
            vol-desired-size (gen/choose 10 100)
            vol-protected? gen/boolean
            vol-attached-to (gen/elements [nil "guix-builder" "other-srv"])
            want-vol-attached? gen/boolean
            orphan-managed-fw? gen/boolean
            unmanaged-fw? gen/boolean
            allow-destroy? gen/boolean]
    (let [desired {:schema-version 1
                   :managed-label ["managed-by" "guix-infra"]
                   :ssh-keys [{:name "guix-builder"
                               :public-key "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAITEST key@host"}]
                   :firewalls [{:name "guix-builder"
                                :rules fw-rules
                                :apply-to-servers ["guix-builder"]}]
                   :servers [{:name "guix-builder"
                              :server-type "cax21"
                              :location "hel1"
                              :protect? true}]
                   :volumes [{:name "cache-vol"
                              :size vol-desired-size
                              :location "hel1"
                              :protect? true
                              :attach-to (when want-vol-attached? "guix-builder")}]}
          live {:ssh-keys (if fw-present?
                            [{:id 1 :name "guix-builder"
                              :public-key "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAITEST other-comment"
                              :labels {"managed-by" "guix-infra"}}]
                            [])
                :firewalls (cond-> []
                             fw-present?
                             (conj {:id 10 :name "guix-builder"
                                    :rules (vec (concat (reverse fw-rules) extra-live-rules))
                                    :applied-to (if (and fw-attached? srv-present?)
                                                  [{:type "server" :server-id 100}]
                                                  [])
                                    :labels (if srv-labeled? {"managed-by" "guix-infra"} {})})
                             orphan-managed-fw?
                             (conj {:id 11 :name "old-managed-fw"
                                    :rules [] :applied-to []
                                    :labels {"managed-by" "guix-infra"}})
                             unmanaged-fw?
                             (conj {:id 12 :name "manual-unmanaged-fw"
                                    :rules [] :applied-to []
                                    :labels {}}))
                :servers (cond-> []
                           srv-present?
                           (conj {:id 100 :name "guix-builder"
                                  :server-type "cax21" :location "hel1"
                                  :delete-protection srv-protected?
                                  :labels (if srv-labeled? {"managed-by" "guix-infra"} {})}))
                :volumes (cond-> []
                           vol-present?
                           (conj {:id 200 :name "cache-vol"
                                  :size vol-live-size :location "hel1"
                                  :server-name vol-attached-to
                                  :delete-protection vol-protected?
                                  :labels {}}))}
          opts {:allow-destroy (if allow-destroy? #{"old-managed-fw"} #{})}]
      {:desired desired :live live :opts opts})))

(deftest planner-convergence-idempotency-and-safety-pbt
  (let [reached (atom #{})
        prop (prop/for-all [{:keys [desired live opts]} gen-scenario]
               (let [ops (hi/plan desired live opts)
                     actions (hi/actionable-ops ops)
                     blocks (hi/blocking-errors ops)
                     after (hi/simulate-apply live actions)
                     second-ops (hi/plan desired after opts)
                     second-actions (hi/actionable-ops second-ops)
                     desired-fw-names (set (map :name (:firewalls desired)))
                     unmanaged? (fn [fw] (and (not (hi/managed? desired fw))
                                              (not (desired-fw-names (:name fw)))))
                     unmanaged-before (set (filter unmanaged? (:firewalls live)))
                     unmanaged-after (set (filter unmanaged? (:firewalls after)))
                     vol-before (first (filter #(= "cache-vol" (:name %)) (:volumes live)))
                     vol-after (first (filter #(= "cache-vol" (:name %)) (:volumes after)))]
                 (doseq [op ops] (swap! reached conj (:op op)))
                 (and
                  ;; 1. Unmanaged firewalls are never deleted or mutated.
                  (= unmanaged-before unmanaged-after)
                  ;; 2. No shrink op ever reduces a volume's size.
                  (or (nil? vol-before) (>= (:size vol-after) (:size vol-before)))
                  ;; 3. If a volume shrink was attempted, a blocking error was emitted.
                  (or (nil? vol-before)
                      (>= (:size (first (:volumes desired))) (:size vol-before))
                      (some #(= :refuse-shrink-volume (:op %)) blocks))
                  ;; 4. When there are no blocking errors, one apply converges completely
                  ;;    and a second plan has zero actionable ops (idempotent).
                  (or (seq blocks) (empty? second-actions))
                  ;; 5. After apply (without blocking errors), live firewall rules match desired set.
                  (or (seq blocks)
                      (hi/rules-equal?
                       (:rules (first (:firewalls desired)))
                       (:rules (first (filter #(= "guix-builder" (:name %)) (:firewalls after)))))))))
        seed (or (some-> (System/getenv "PROP_SEED") parse-long) 20261225)
        res (tc/quick-check 250 prop :seed seed)]
    (is (:pass? res) (pr-str (select-keys res [:seed :shrunk])))
    ;; Reach assertions: verify all critical planner paths were exercised.
    (doseq [expected [:create-firewall :set-firewall-rules :apply-firewall-to-server
                      :enable-server-protection :create-volume :resize-volume
                      :refuse-shrink-volume :delete-firewall :refuse-delete-protected]]
      (is (contains? @reached expected) (str "expected PBT to reach " expected ", saw: " @reached)))))

(deftest repo-hetzner-edn-matches-nftables-and-topology
  (let [spec (hi/read-spec root hi/default-spec-path)
        nft (slurp (str (fs/path root "modules/engstrand/builder/nftables.conf")))
        topo (slurp (str (fs/path root "modules/engstrand/topology.scm")))
        bscm (slurp (str (fs/path root "modules/engstrand/system/builder.scm")))]
    (is (empty? (hi/check-sync-problems spec nft topo bscm)))
    (is (seq (hi/check-sync-problems
              (assoc-in spec [:firewalls 0 :rules]
                        [{:direction "in" :protocol "tcp" :port "22" :source-ips ["0.0.0.0/0"]}])
              nft topo bscm))
        "detects firewall drift against nftables.conf")))

(deftest decode-live-maps-hcloud-json-schema
  (let [raw {:ssh-keys [{:id 1 :name "guix-builder" :public_key "ssh-ed25519 AAAA k" :labels {}}]
             :servers [{:id 42 :name "guix-builder" :server_type {:name "cax21"}
                        :datacenter {:location {:name "hel1"}}
                        :protection {:delete true} :labels {"managed-by" "guix-infra"}}]
             :firewalls [{:id 7 :name "guix-builder"
                          :rules [{:direction "in" :protocol "udp" :port "41641" :source_ips ["0.0.0.0/0" "::/0"]}]
                          :applied_to [{:type "server" :server {:id 42}}]
                          :labels {"managed-by" "guix-infra"}}]
             :volumes []}
        live (hi/decode-live raw)
        spec (hi/read-spec root hi/default-spec-path)]
    (is (= "guix-builder" (get-in live [:firewalls 0 :applied-to 0 :server-name])))
    (is (empty? (hi/actionable-ops (hi/plan (assoc spec :ssh-keys []) live))))))

(deftest decode-live-hcloud-171-shapes
  (let [raw {:ssh-keys [{:id 1 :name "guix-builder" :public_key "ssh-ed25519 BBBB k2"
                         :labels {:managed-by "guix-infra"}}]
             :servers [{:id 42 :name "guix-builder" :server_type {:name "cax21"}
                        :location {:name "hel1"} :datacenter nil
                        :protection {:delete true} :labels {:managed-by "guix-infra"}}]
             :firewalls [{:id 7 :name "guix-builder" :rules []
                          :applied_to [{:type "server" :server {:id 42}}]
                          :labels {:managed-by "guix-infra"}}]
             :volumes []}
        live (hi/decode-live raw)
        spec (-> (hi/read-spec root hi/default-spec-path)
                 (assoc :ssh-keys [{:name "guix-builder"
                                    :public-key "ssh-ed25519 AAAA k1"
                                    :public-keys ["ssh-ed25519 AAAA k1" "ssh-ed25519 BBBB k2"]}])
                 (update :firewalls (fn [fws] (mapv #(assoc % :rules []) fws))))
        ops (hi/plan spec live)]
    (is (= "hel1" (get-in live [:servers 0 :location])))
    (is (= {"managed-by" "guix-infra"} (get-in live [:firewalls 0 :labels])))
    (is (empty? (filter #(= :warn-ssh-key-drift (:op %)) ops)))
    (is (empty? (hi/actionable-ops ops)) (pr-str ops))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
