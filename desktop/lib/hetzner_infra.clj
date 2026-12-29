(ns hetzner-infra
  "Declarative Hetzner Cloud reconciler over the Hetzner Cloud REST API v1.
  Pure core (`plan`, `simulate-apply`, `check-sync-problems`) is separated from
  the thin HTTP execution boundary so convergence, idempotency, and safety
  invariants are property-tested offline."
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.set :as set]
            [clojure.string :as str]))

(def default-spec-path "infra/hetzner.edn")

(defn- canonical-port [p]
  (when (some? p) (str/trim (str p))))

(defn normalize-rule
  "Canonical form of a Hetzner firewall rule for order-independent comparison.
  Descriptions are kept in desired rules for readability on apply, but excluded
  from equality so cosmetic descriptions never trigger churn."
  [r]
  (let [dir (str/lower-case (str (or (:direction r) "in")))
        proto (str/lower-case (str (or (:protocol r) "")))
        port (when-not (#{"icmp" "esp" "gre"} proto) (canonical-port (:port r)))
        ips (fn [k] (->> (or (get r k) []) (map str) distinct sort vec))]
    (cond-> {:direction dir :protocol proto}
      port (assoc :port port)
      (= dir "in") (assoc :source-ips (ips :source-ips))
      (= dir "out") (assoc :destination-ips (ips :destination-ips)))))

(defn rule-key [r]
  (normalize-rule r))

(defn rules-equal? [a b]
  (= (set (map rule-key a)) (set (map rule-key b))))

(defn managed?
  "True when a live resource carries the spec's managed-by label."
  [spec live-res]
  (let [[k v] (or (:managed-label spec) ["managed-by" "guix-infra"])]
    (= v (get (:labels live-res) k))))

(defn- managed-label-map [spec]
  (let [[k v] (or (:managed-label spec) ["managed-by" "guix-infra"])]
    {k v}))

(defn- by-name [xs]
  (into {} (map (juxt :name identity)) xs))

(defn- firewall-server-names [fw live-servers-by-id]
  (->> (:applied-to fw)
       (keep (fn [target]
               (when (= "server" (:type target))
                 (or (:server-name target)
                     (:name (get live-servers-by-id (:server-id target)))))))
       set))

(defn- ssh-key-body
  "Normalize an OpenSSH public key line to `<type> <base64>` (ignoring trailing comment)."
  [s]
  (when (string? s)
    (let [parts (->> (str/split (str/trim s) #"\s+") (remove str/blank?))]
      (when (>= (count parts) 2)
        (str (first parts) " " (second parts))))))

(defn resolve-ssh-keys
  "Resolve :public-key-file entries in SPEC relative to ROOT into :public-key strings
  (using the first non-blank, non-comment key line if the file holds several)."
  [spec root]
  (update spec :ssh-keys
          (fn [ks]
            (mapv (fn [k]
                    (if-let [f (:public-key-file k)]
                      (let [p (fs/path root f)
                            lines (when (fs/exists? p)
                                   (->> (str/split-lines (slurp (str p)))
                                        (map str/trim)
                                        (remove #(or (str/blank? %) (str/starts-with? % "#")))
                                        seq))]
                        (cond-> k lines (assoc :public-key (first lines) :public-keys (vec lines))))
                      k))
                  ks))))

(defn plan
  "Compute an ordered vector of reconciliation ops from DESIRED spec and LIVE
  Hetzner state.

  LIVE shape:
  {:ssh-keys  [{:id .. :name .. :public-key .. :labels {..}}]
   :firewalls [{:id .. :name .. :rules [...] :applied-to [{:type \"server\" :server-id .. :server-name ..}] :labels {..}}]
   :servers   [{:id .. :name .. :server-type .. :location .. :delete-protection bool :labels {..}}]
   :volumes   [{:id .. :name .. :size GB :location .. :server-name str-or-nil :delete-protection bool :labels {..}]}

  OPTS:
  {:allow-destroy #{\"name\" ...}}"
  ([desired live] (plan desired live {}))
  ([desired live opts]
   (let [allow-destroy (set (:allow-destroy opts))
         label-map (managed-label-map desired)
         [mk mv] (or (:managed-label desired) ["managed-by" "guix-infra"])
         live-keys (by-name (:ssh-keys live))
         live-fws (by-name (:firewalls live))
         live-srvs (by-name (:servers live))
         live-srvs-by-id (into {} (keep (fn [s] (when (:id s) [(:id s) s]))) (:servers live))
         live-vols (by-name (:volumes live))
         desired-fw-names (set (map :name (:firewalls desired)))
         desired-vol-names (set (map :name (:volumes desired)))
         ops (transient [])]

     (doseq [dk (:ssh-keys desired)
             :let [lk (get live-keys (:name dk))]]
       (cond
         (nil? lk)
         (if (str/blank? (:public-key dk))
           (conj! ops {:op :error :kind :ssh-key :name (:name dk)
                       :reason "missing :public-key (or unreadable :public-key-file)"})
           (conj! ops {:op :create-ssh-key :kind :ssh-key :name (:name dk)
                       :public-key (:public-key dk) :labels label-map}))

         (and (:public-key dk)
              (not (some #(= (ssh-key-body %) (ssh-key-body (:public-key lk)))
                         (or (:public-keys dk) [(:public-key dk)]))))
         (conj! ops {:op :warn-ssh-key-drift :kind :ssh-key :name (:name dk)
                     :reason "live Hetzner SSH key differs from spec; rotate explicitly"})))

     (doseq [dfw (:firewalls desired)
             :let [lfw (get live-fws (:name dfw))
                   desired-srvs (set (:apply-to-servers dfw))
                   live-attached (if lfw (firewall-server-names lfw live-srvs-by-id) #{})]]
       (when (nil? lfw)
         (conj! ops {:op :create-firewall :kind :firewall :name (:name dfw)
                     :rules (vec (:rules dfw)) :labels label-map}))
       (when (and lfw (not (rules-equal? (:rules dfw) (:rules lfw))))
         (conj! ops {:op :set-firewall-rules :kind :firewall :name (:name dfw)
                     :rules (vec (:rules dfw))
                     :from (vec (sort-by pr-str (map normalize-rule (:rules lfw))))
                     :to (vec (sort-by pr-str (map normalize-rule (:rules dfw))))}))
       (when (and lfw (not= mv (get (:labels lfw) mk)))
         (conj! ops {:op :set-firewall-labels :kind :firewall :name (:name dfw)
                     :labels (merge (:labels lfw) label-map)}))
       (doseq [sname (sort (set/difference desired-srvs live-attached))]
         (when (contains? live-srvs sname)
           (conj! ops {:op :apply-firewall-to-server :kind :firewall
                       :name (:name dfw) :server sname})))
       (doseq [sname (sort (set/difference live-attached desired-srvs))]
         (conj! ops {:op :remove-firewall-from-server :kind :firewall
                     :name (:name dfw) :server sname})))

     (doseq [ds (:servers desired)
             :let [ls (get live-srvs (:name ds))]]
       (cond
         (nil? ls)
         (conj! ops {:op :warn-missing-server :kind :server :name (:name ds)
                     :reason "server does not exist yet; create with `make builder ACTION=create`"})

         :else
         (do
           (when (and (:server-type ds) (:server-type ls)
                      (not= (:server-type ds) (:server-type ls)))
             (conj! ops {:op :warn-server-type-drift :kind :server :name (:name ds)
                         :desired (:server-type ds) :live (:server-type ls)}))
           (when (and (:location ds) (:location ls)
                      (not= (:location ds) (:location ls)))
             (conj! ops {:op :warn-server-location-drift :kind :server :name (:name ds)
                         :desired (:location ds) :live (:location ls)}))
           (when (not= mv (get (:labels ls) mk))
             (conj! ops {:op :set-server-labels :kind :server :name (:name ds)
                         :labels (merge (:labels ls) label-map)}))
           (when (and (:protect? ds) (not (:delete-protection ls)))
             (conj! ops {:op :enable-server-protection :kind :server :name (:name ds)})))))

     (doseq [dv (:volumes desired)
             :let [lv (get live-vols (:name dv))]]
       (cond
         (nil? lv)
         (do
           (conj! ops {:op :create-volume :kind :volume :name (:name dv)
                       :size (:size dv) :location (:location dv)
                       :format (or (:format dv) "ext4")
                       :labels label-map})
           (when (:protect? dv)
             (conj! ops {:op :enable-volume-protection :kind :volume :name (:name dv)}))
           (when (and (:attach-to dv) (contains? live-srvs (:attach-to dv)))
             (conj! ops {:op :attach-volume :kind :volume :name (:name dv)
                         :server (:attach-to dv)})))

         :else
         (do
           (when (and (:location dv) (:location lv) (not= (:location dv) (:location lv)))
             (conj! ops {:op :error :kind :volume :name (:name dv)
                         :reason (str "cannot move volume from " (:location lv) " to " (:location dv))}))
           (when (< (:size dv) (:size lv))
             (conj! ops {:op :refuse-shrink-volume :kind :volume :name (:name dv)
                         :live (:size lv) :desired (:size dv)
                         :reason "Hetzner volumes cannot be shrunk"}))
           (when (> (:size dv) (:size lv))
             (conj! ops {:op :resize-volume :kind :volume :name (:name dv)
                         :from (:size lv) :to (:size dv)}))
           (when (not= mv (get (:labels lv) mk))
             (conj! ops {:op :set-volume-labels :kind :volume :name (:name dv)
                         :labels (merge (:labels lv) label-map)}))
           (when (and (:protect? dv) (not (:delete-protection lv)))
             (conj! ops {:op :enable-volume-protection :kind :volume :name (:name dv)}))
           (let [cur-srv (:server-name lv)
                 want-srv (:attach-to dv)]
             (when (and cur-srv (not= cur-srv want-srv))
               (conj! ops {:op :detach-volume :kind :volume :name (:name dv) :server cur-srv}))
             (when (and want-srv (not= cur-srv want-srv) (contains? live-srvs want-srv))
               (conj! ops {:op :attach-volume :kind :volume :name (:name dv) :server want-srv}))))))

     (doseq [lfw (sort-by :name (:firewalls live))
             :when (and (managed? desired lfw) (not (contains? desired-fw-names (:name lfw))))]
       (if (contains? allow-destroy (:name lfw))
         (do
           (doseq [sname (sort (firewall-server-names lfw live-srvs-by-id))]
             (conj! ops {:op :remove-firewall-from-server :kind :firewall
                         :name (:name lfw) :server sname}))
           (conj! ops {:op :delete-firewall :kind :firewall :name (:name lfw)}))
         (conj! ops {:op :refuse-delete-protected :kind :firewall :name (:name lfw)
                     :reason "pass --allow-destroy to delete managed firewall"})))

     (doseq [lv (sort-by :name (:volumes live))
             :when (and (managed? desired lv) (not (contains? desired-vol-names (:name lv))))]
       (if (and (contains? allow-destroy (:name lv)) (not (:delete-protection lv)))
         (do
           (when (:server-name lv)
             (conj! ops {:op :detach-volume :kind :volume :name (:name lv) :server (:server-name lv)}))
           (conj! ops {:op :delete-volume :kind :volume :name (:name lv)}))
         (conj! ops {:op :refuse-delete-protected :kind :volume :name (:name lv)
                     :reason (if (:delete-protection lv)
                               "volume has delete_protection enabled"
                               "pass --allow-destroy to delete managed volume")})))

     (persistent! ops))))

(def blocking-ops #{:error :refuse-shrink-volume :refuse-delete-protected})
(def warning-ops #{:warn-missing-server :warn-server-type-drift :warn-server-location-drift :warn-ssh-key-drift})

(defn actionable-ops [ops]
  (remove #(or (blocking-ops (:op %)) (warning-ops (:op %))) ops))

(defn blocking-errors [ops]
  (filter #(blocking-ops (:op %)) ops))

(defn simulate-apply
  "Pure transition function applying OPS to a simulated LIVE cloud state.
  Used by property tests to verify convergence, idempotency, and ordering."
  [live ops]
  (reduce
   (fn [st op]
     (case (:op op)
       :create-ssh-key
       (update st :ssh-keys (fnil conj [])
               {:name (:name op) :public-key (:public-key op) :labels (:labels op)})

       :create-firewall
       (update st :firewalls (fnil conj [])
               {:name (:name op) :rules (:rules op) :applied-to [] :labels (:labels op)})

       :set-firewall-rules
       (update st :firewalls
               (fn [fws] (mapv #(if (= (:name %) (:name op)) (assoc % :rules (:rules op)) %) fws)))

       :set-firewall-labels
       (update st :firewalls
               (fn [fws] (mapv #(if (= (:name %) (:name op)) (assoc % :labels (:labels op)) %) fws)))

       :apply-firewall-to-server
       (update st :firewalls
               (fn [fws]
                 (mapv #(if (= (:name %) (:name op))
                          (update % :applied-to (fnil conj []) {:type "server" :server-name (:server op)})
                          %)
                       fws)))

       :remove-firewall-from-server
       (let [srv-by-id (into {} (keep (fn [s] (when (:id s) [(:id s) (:name s)]))) (:servers st))]
         (update st :firewalls
                 (fn [fws]
                   (mapv #(if (= (:name %) (:name op))
                            (update % :applied-to
                                    (fn [at]
                                      (vec (remove (fn [t]
                                                     (= (:server op)
                                                        (or (:server-name t) (get srv-by-id (:server-id t)))))
                                                   at))))
                            %)
                         fws))))

       :delete-firewall
       (update st :firewalls (fn [fws] (vec (remove #(= (:name %) (:name op)) fws))))

       :set-server-labels
       (update st :servers
               (fn [srvs] (mapv #(if (= (:name %) (:name op)) (assoc % :labels (:labels op)) %) srvs)))

       :enable-server-protection
       (update st :servers
               (fn [srvs] (mapv #(if (= (:name %) (:name op)) (assoc % :delete-protection true) %) srvs)))

       :create-volume
       (update st :volumes (fnil conj [])
               {:name (:name op) :size (:size op) :location (:location op)
                :server-name nil :delete-protection false :labels (:labels op)})

       :resize-volume
       (update st :volumes
               (fn [vs] (mapv #(if (= (:name %) (:name op)) (assoc % :size (:to op)) %) vs)))

       :set-volume-labels
       (update st :volumes
               (fn [vs] (mapv #(if (= (:name %) (:name op)) (assoc % :labels (:labels op)) %) vs)))

       :enable-volume-protection
       (update st :volumes
               (fn [vs] (mapv #(if (= (:name %) (:name op)) (assoc % :delete-protection true) %) vs)))

       :attach-volume
       (update st :volumes
               (fn [vs] (mapv #(if (= (:name %) (:name op)) (assoc % :server-name (:server op)) %) vs)))

       :detach-volume
       (update st :volumes
               (fn [vs] (mapv #(if (= (:name %) (:name op)) (assoc % :server-name nil) %) vs)))

       :delete-volume
       (update st :volumes (fn [vs] (vec (remove #(= (:name %) (:name op)) vs))))

       st))
   live ops))

(defn parse-nftables-public-ports
  "Extract public (non-interface-scoped) accepted ports from nftables.conf as
  a set of [protocol port-str] pairs."
  [nftables-text]
  (->> (str/split-lines (or nftables-text ""))
       (remove #(re-find #"^\s*#" %))
       (remove #(str/includes? % "iifname"))
       (remove #(str/includes? % "iif lo"))
       (mapcat (fn [line]
                 (when (str/includes? line "accept")
                   (for [[_ proto port] (re-seq #"\b(tcp|udp)\s+dport\s+(\d+)\b" line)]
                     [proto port]))))
       set))

(defn parse-topology-tailscale-port [topology-text]
  (second (re-find #"\(define\s+%tailscale-port\s+(\d+)\)" (or topology-text ""))))

(defn check-sync-problems
  "Verify infra/hetzner.edn agrees with modules/engstrand/builder/nftables.conf
  and modules/engstrand/topology.scm (and modules/engstrand/system/builder.scm)."
  [spec nftables-text topology-text builder-scm-text]
  (let [problems (transient [])
        fw (first (filter #(= "guix-builder" (:name %)) (:firewalls spec)))
        srv (first (filter #(= "guix-builder" (:name %)) (:servers spec)))
        nft-ports (parse-nftables-public-ports nftables-text)
        ts-port (parse-topology-tailscale-port topology-text)
        scm-type (second (re-find #"\(define\s+%builder-server-type\s+\"([^\"]+)\"\)" (or builder-scm-text "")))]
    (when-not fw
      (conj! problems "infra/hetzner.edn: missing firewall \"guix-builder\""))
    (when-not srv
      (conj! problems "infra/hetzner.edn: missing server \"guix-builder\""))
    (when (and fw (seq nft-ports))
      (let [fw-ports (->> (:rules fw)
                          (filter #(= "in" (:direction %)))
                          (map (fn [r] [(:protocol r) (canonical-port (:port r))]))
                          set)]
        (when (not= fw-ports nft-ports)
          (conj! problems (str "firewall port mismatch: hetzner.edn has " (pr-str fw-ports)
                               " but nftables.conf has " (pr-str nft-ports))))))
    (when (and fw ts-port)
      (let [has-ts? (some #(and (= "in" (:direction %))
                                (= "udp" (:protocol %))
                                (= ts-port (canonical-port (:port %))))
                          (:rules fw))]
        (when-not has-ts?
          (conj! problems (str "hetzner.edn firewall guix-builder does not admit %tailscale-port udp/" ts-port)))))
    (when (and srv scm-type (not= (:server-type srv) scm-type))
      (conj! problems (str "server-type mismatch: hetzner.edn has " (:server-type srv)
                           " but builder.scm has " scm-type)))
    (when (and srv (not (:protect? srv)))
      (conj! problems "hetzner.edn server guix-builder must set :protect? true"))
    (persistent! problems)))

(defn read-token []
  (or (not-empty (System/getenv "HCLOUD_TOKEN"))
      (let [f (or (System/getenv "BUILDER_TOKEN")
                  (str (fs/home) "/.config/guix-builder/hcloud-token"))]
        (when (fs/exists? f) (str/trim (slurp f))))))

(defn- hcloud-base-url []
  (str/replace (or (not-empty (System/getenv "HCLOUD_ENDPOINT")) "https://api.hetzner.cloud/v1")
               #"/+$" ""))

(defn- hcloud-api!
  ([token method path] (hcloud-api! token method path nil))
  ([token method path body]
   (when (str/blank? token)
     (throw (ex-info "HCLOUD_TOKEN not set and ~/.config/guix-builder/hcloud-token not found" {})))
   (let [url (str (hcloud-base-url) path)
         headers (cond-> {"Authorization" (str "Bearer " token)}
                   body (assoc "Content-Type" "application/json"))
         {:keys [status] resp-body :body}
         (http/request (cond-> {:method method
                                :uri url
                                :headers headers
                                :throw false}
                         body (assoc :body (json/generate-string body))))]
     (if (and status (<= 200 status 299))
       (when-not (str/blank? resp-body) (json/parse-string resp-body true))
       (throw (ex-info (str "Hetzner API " (str/upper-case (name method)) " " path
                            " failed (HTTP " status "): " (str/trim (str resp-body)))
                       {:status status :path path :body resp-body}))))))

(defn- hcloud-list! [token path k]
  (loop [page 1 acc []]
    (let [sep (if (str/includes? path "?") "&" "?")
          resp (hcloud-api! token :get (str path sep "per_page=50&page=" page))
          items (get resp k [])
          acc (into acc items)
          next-page (get-in resp [:meta :pagination :next_page])]
      (if next-page (recur next-page acc) acc))))

(defn- find-id-by-name! [token path k name]
  (let [item (first (filter #(= name (:name %)) (hcloud-list! token path k)))]
    (when-not (:id item)
      (throw (ex-info (str "Hetzner resource not found: " path " name=" name) {:path path :name name})))
    (:id item)))

(defn- lbls
  "Labels with string keys (hcloud JSON is parsed with keywordized keys)."
  [x]
  (into {} (map (fn [[k v]] [(name k) (str v)])) (:labels x)))

(defn decode-live
  "Convert raw `hcloud ... -o json` lists into the normalized LIVE map expected by `plan`."
  [{:keys [ssh-keys firewalls servers volumes]}]
  (let [srv-name-by-id (into {} (map (juxt :id :name)) servers)]
    {:ssh-keys
     (mapv (fn [k] {:id (:id k) :name (:name k) :public-key (:public_key k)
                    :labels (lbls k)})
           ssh-keys)
     :firewalls
     (mapv (fn [fw]
             {:id (:id fw)
              :name (:name fw)
              :labels (lbls fw)
              :rules (mapv (fn [r]
                             (cond-> {:direction (:direction r) :protocol (:protocol r)}
                               (:port r) (assoc :port (str (:port r)))
                               (seq (:source_ips r)) (assoc :source-ips (vec (:source_ips r)))
                               (seq (:destination_ips r)) (assoc :destination-ips (vec (:destination_ips r)))
                               (:description r) (assoc :description (:description r))))
                           (:rules fw))
              :applied-to (mapv (fn [a]
                                  (let [sid (get-in a [:server :id])]
                                    {:type (:type a)
                                     :server-id sid
                                     :server-name (get srv-name-by-id sid)}))
                                (:applied_to fw))})
           firewalls)
     :servers
     (mapv (fn [s]
             {:id (:id s)
              :name (:name s)
              :server-type (get-in s [:server_type :name])
              :location (or (get-in s [:location :name]) (get-in s [:datacenter :location :name]))
              :delete-protection (boolean (get-in s [:protection :delete]))
              :labels (lbls s)})
           servers)
     :volumes
     (mapv (fn [v]
             {:id (:id v)
              :name (:name v)
              :size (:size v)
              :location (get-in v [:location :name])
              :server-name (get srv-name-by-id (:server v))
              :delete-protection (boolean (get-in v [:protection :delete]))
              :labels (lbls v)})
           volumes)}))

(defn fetch-live! [token]
  (decode-live
   {:ssh-keys (hcloud-list! token "/ssh_keys" :ssh_keys)
    :firewalls (hcloud-list! token "/firewalls" :firewalls)
    :servers (hcloud-list! token "/servers" :servers)
    :volumes (hcloud-list! token "/volumes" :volumes)}))

(defn- rules-payload [rules]
  (mapv (fn [r]
          (cond-> {:direction (:direction r) :protocol (:protocol r)}
            (:port r) (assoc :port (str (:port r)))
            (seq (:source-ips r)) (assoc :source_ips (vec (:source-ips r)))
            (seq (:destination-ips r)) (assoc :destination_ips (vec (:destination-ips r)))
            (:description r) (assoc :description (:description r))))
        rules))

(defn execute-op! [token op]
  (case (:op op)
    :create-ssh-key
    (hcloud-api! token :post "/ssh_keys"
                 {:name (:name op) :public_key (:public-key op) :labels (:labels op)})

    :create-firewall
    (hcloud-api! token :post "/firewalls"
                 {:name (:name op) :rules (rules-payload (:rules op)) :labels (:labels op)})

    :set-firewall-rules
    (let [id (find-id-by-name! token "/firewalls" :firewalls (:name op))]
      (hcloud-api! token :post (str "/firewalls/" id "/actions/set_rules")
                   {:rules (rules-payload (:rules op))}))

    :set-firewall-labels
    (let [id (find-id-by-name! token "/firewalls" :firewalls (:name op))]
      (hcloud-api! token :put (str "/firewalls/" id) {:labels (:labels op)}))

    :apply-firewall-to-server
    (let [fw-id (find-id-by-name! token "/firewalls" :firewalls (:name op))
          srv-id (find-id-by-name! token "/servers" :servers (:server op))]
      (hcloud-api! token :post (str "/firewalls/" fw-id "/actions/apply_to_resources")
                   {:apply_to [{:type "server" :server {:id srv-id}}]}))

    :remove-firewall-from-server
    (let [fw-id (find-id-by-name! token "/firewalls" :firewalls (:name op))
          srv-id (find-id-by-name! token "/servers" :servers (:server op))]
      (hcloud-api! token :post (str "/firewalls/" fw-id "/actions/remove_from_resources")
                   {:remove_from [{:type "server" :server {:id srv-id}}]}))

    :delete-firewall
    (let [id (find-id-by-name! token "/firewalls" :firewalls (:name op))]
      (hcloud-api! token :delete (str "/firewalls/" id)))

    :set-server-labels
    (let [id (find-id-by-name! token "/servers" :servers (:name op))]
      (hcloud-api! token :put (str "/servers/" id) {:labels (:labels op)}))

    :enable-server-protection
    (let [id (find-id-by-name! token "/servers" :servers (:name op))]
      (hcloud-api! token :post (str "/servers/" id "/actions/change_protection")
                   {:delete true :rebuild true}))

    :create-volume
    (hcloud-api! token :post "/volumes"
                 {:name (:name op) :size (:size op) :location (:location op)
                  :format (:format op) :labels (:labels op)})

    :resize-volume
    (let [id (find-id-by-name! token "/volumes" :volumes (:name op))]
      (hcloud-api! token :post (str "/volumes/" id "/actions/resize") {:size (:to op)}))

    :set-volume-labels
    (let [id (find-id-by-name! token "/volumes" :volumes (:name op))]
      (hcloud-api! token :put (str "/volumes/" id) {:labels (:labels op)}))

    :enable-volume-protection
    (let [id (find-id-by-name! token "/volumes" :volumes (:name op))]
      (hcloud-api! token :post (str "/volumes/" id "/actions/change_protection") {:delete true}))

    :attach-volume
    (let [vol-id (find-id-by-name! token "/volumes" :volumes (:name op))
          srv-id (find-id-by-name! token "/servers" :servers (:server op))]
      (hcloud-api! token :post (str "/volumes/" vol-id "/actions/attach") {:server srv-id}))

    :detach-volume
    (let [vol-id (find-id-by-name! token "/volumes" :volumes (:name op))]
      (hcloud-api! token :post (str "/volumes/" vol-id "/actions/detach") {}))

    :delete-volume
    (let [id (find-id-by-name! token "/volumes" :volumes (:name op))]
      (hcloud-api! token :delete (str "/volumes/" id)))

    nil))

(defn format-op [op]
  (let [sym (cond
              (blocking-ops (:op op)) "!"
              (warning-ops (:op op)) "?"
              (str/starts-with? (name (:op op)) "create-") "+"
              (str/starts-with? (name (:op op)) "delete-") "-"
              :else "~")]
    (str sym " " (name (:op op)) " " (name (:kind op)) "/" (:name op)
         (when (:server op) (str " server=" (:server op)))
         (when (:size op) (str " size=" (:size op) "GB"))
         (when (and (:from op) (:to op) (number? (:to op))) (str " " (:from op) "GB->" (:to op) "GB"))
         (when (:reason op) (str " (" (:reason op) ")")))))

(defn read-spec [root path]
  (-> (edn/read-string (slurp (str (fs/path root path))))
      (resolve-ssh-keys root)))
