#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[clojure.string :as str]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])
(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[stale] '[stale.collect :as collect] '[runtime-dir])

(defn item [name] (str "/gnu/store/" (apply str (repeat 32 "a")) "-" name))
(def old-bb (str/replace (item "babashka-1.0") "aaaa" "bbbb"))
(def new-bb (item "babashka-1.1"))

(def base
  {:boot {:current {:kernel (item "linux-7.2/Image") :initrd "i" :args "a" :firmware "f"}
          :booted {:kernel (item "linux-7.2/Image") :initrd "i" :args "a" :firmware "f"}}
   :system {:current (item "system") :latest (item "system") :generation-ms 5000}
   :config ["modules/a.scm" 4000]
   :home {:active (item "home") :latest (item "home") :generation-ms 5000}
   :closure #{new-bb (item "roder-0.1")}
   :services [] :procs [] :sources {} :stamps {} :restartable #{"tailscaled" "roder"}})

(defn row [facts id] (some #(when (= id (:id %)) %) (stale/assess facts)))
(defn stale? [r] (= :stale (:state r)))
(defn auto? [r] (some? (get-in r [:fix :run])))
(def seed (or (some-> (System/getenv "STALE_SEED") parse-long) 20261219))
(defn prop-ok? [n p]
  (let [r (tc/quick-check n p :seed seed)]
    (or (true? (:pass? r))
        (println "STALE_SEED:" (:seed r) "shrunk:" (pr-str (get-in r [:shrunk :smallest]))))))

(defn reached?
  "Whether N trials of P pass and hit every one of LABELS, which P adds to the set in SEEN."
  [n seen labels p]
  (and (prop-ok? n p)
       (or (every? @seen labels) (println "never reached:" (remove @seen labels)))))

(defn with-service [facts scope name & {:keys [exe start files] :or {exe new-bb start 10000}}]
  (let [pid (+ 100 (count (:procs facts)))]
    (-> facts
        (update :services conj {:scope scope :name name :pid pid :command (str exe "/bin/x")})
        (update :procs conj {:pid pid :start-ms start :argv [(str exe "/bin/x")] :exe (str exe "/bin/x") :files (or files {})}))))

(def varv-edn "/r/projects/varv/bb.edn")
(defn varv-proc [pid ppid & args] {:pid pid :ppid ppid :start-ms 1000 :exe (str new-bb "/bin/snabb") :files {} :argv (into ["snabb" "--config" varv-edn] args)})

(defn varv-facts [changed]
  (-> base
      (update :services conj {:scope :home :name "varv-super" :pid 200 :command "snabb varv super serve"})
      (assoc :procs [{:pid 150 :ppid 1 :argv ["/gnu/bin/guile" "--no-auto-compile" "/gnu/bin/shepherd" "--config" "c.scm"] :start-ms 10}
                     {:pid 250 :ppid 150 :argv ["session-host"] :start-ms 10}
                     (varv-proc 200 150 "-m" "varv.main" "super" "serve")
                     (varv-proc 300 250 "-m" "varv.main" "acp" "--id" "router")
                     (varv-proc 301 300 "-e" "(require '[babashka.nrepl.server :as srv])")
                     {:pid 302 :ppid 300 :argv ["claude" "--mcp-config" (str "{\"args\":[\"" varv-edn "\"]}")] :start-ms 1000}
                     (varv-proc 303 302 "-m" "varv.mcp")
                     (varv-proc 400 250 "-m" "varv.main" "acp" "--id" "super-W9")
                     (varv-proc 401 400 "-e" "(require '[babashka.nrepl.server :as srv])")
                     {:pid 402 :ppid 400 :argv ["claude"] :start-ms 1000}
                     (varv-proc 403 402 "-m" "varv.mcp")
                     (varv-proc 500 1 "-m" "varv.mcp")
                     (varv-proc 501 150 "-m" "varv.mcp")])
      (assoc :varv {:src (merge {"heavy.clj" 500 "acp.clj" 500 "bb.edn" 100} changed)
                    :ns {"heavy.clj" 'varv.heavy "acp.clj" 'varv.acp} :deps {}
                    :reloadable #{"heavy.clj"}
                    :loads {:controller #{"acp.clj" "bb.edn"} :host #{"acp.clj" "bb.edn"}
                            :acp #{"acp.clj" "bb.edn"} :mcp #{"bb.edn"}
                            :repl #{"heavy.clj" "acp.clj" "bb.edn"}}
                    :ports {301 "/c/router/repl.port" 401 "/c/super-W9/repl.port"}})))

(def protected-ids #{"ca-env" "varv:host" "home:varv-host" "boot" "system:guix-daemon" "tern:73" "segel"})

(def policy-results
  [["a fresh system has no stale or down row"
    (not-any? #(#{:stale :down} (:state %)) (stale/assess base))]

   ["invariant: refresh never auto-restarts kaj (a stale kaj is only ever handed to the new build by kaj reload, which keeps its shells), varv-host, boot, non-restartable system services, unregistered Tern, or core-changed segel"
    (prop-ok? 40
      (prop/for-all [boot-diff (gen/elements [nil :kernel :initrd :args :firmware])
                     kaj-old? gen/boolean
                     ca-bad? gen/boolean
                     host-mode (gen/elements [:running-old :running-src :stopped :disabled])
                     sys-old? gen/boolean
                     segel-mode (gen/elements [:core-diff :unknown-running :src-newer])]
        (let [kaj-old (str (item "kaj-0.1") "/bin/kaj")
              f (cond-> (varv-facts (if (= :running-src host-mode) {"acp.clj" 2000} {}))
                  boot-diff (assoc-in [:boot :current boot-diff] "changed")
                  kaj-old? (-> (assoc :profile-bins {"kaj" (str (item "kaj-0.2") "/bin/kaj")})
                               (update :procs conj {:pid 30 :start-ms 1 :exe kaj-old :argv [kaj-old "server"]}))
                  ca-bad? (assoc :ca-env [{:label "kaj server" :pid 30 :ok? false}])
                  (= :running-old host-mode) (-> (update :services conj {:scope :home :name "varv-host" :pid 600 :command (str old-bb "/bin/snabb")})
                                                 (update :procs conj (assoc (varv-proc 600 150 "-m" "varv.main" "super" "host") :exe (str old-bb "/bin/snabb"))))
                  (= :running-src host-mode) (-> (update :services conj {:scope :home :name "varv-host" :pid 600 :command (str new-bb "/bin/snabb")})
                                                 (update :procs conj (varv-proc 600 150 "-m" "varv.main" "super" "host")))
                  (= :stopped host-mode) (update :services conj {:scope :home :name "varv-host" :stopped? true :disabled? false})
                  (= :disabled host-mode) (update :services conj {:scope :home :name "varv-host" :stopped? true :disabled? true})
                  sys-old? (with-service :system "guix-daemon" :exe old-bb)
                  true (-> (assoc-in [:profile-bins "tern"] (str (item "tern-0.2") "/bin/tern"))
                           (update :procs conj {:pid 73 :start-ms 1000 :exe (str (item "tern-0.1") "/bin/tern") :argv ["varv"] :files {}}))
                  true (-> (update :procs conj {:pid 50 :start-ms 1000 :exe (str (str/replace (item "segel-0.1") "aaaa" "dddd") "/bin/segel")
                                                :argv ["/gnu/store/dddd-segel/bin/segel"] :files {}})
                           (assoc :segel (case segel-mode
                                           :core-diff {:running {:core "c1" :clj "j1"} :profile {:core "c2" :clj "j1"}}
                                           :unknown-running {:running nil :profile {:core "c2" :clj "j1"}}
                                           :src-newer {:running {:core "c1" :clj "j1"} :profile {:core "c1" :clj "j1"}}))
                           (cond-> (= :src-newer segel-mode) (assoc-in [:sources "segel"] ["/h/segel/src/main.zig" 6000]))))
              rows (stale/assess f)
              {:keys [auto manual]} (stale/summary rows)
              auto-ids (set (map :id auto))
              runs (map #(get-in % [:fix :run]) auto)]
          (and (empty? (filter protected-ids auto-ids))
               (every? #(= [:kaj-reload] (get-in % [:fix :run])) (filter #(= "kaj" (:id %)) auto))
               (= kaj-old? (contains? auto-ids "kaj"))
               (not-any? #(= "varv-host" (last %)) runs)
               (not-any? #(= "kaj" (last %)) runs)
               (not-any? #(#{"varv:controller" "varv:super-W9"} (:id %)) (concat auto manual))))))]

   ["invariant: what make switch restarts is pending while its restarts still run, and manual with the reason once they are done; other services never look at them"
    (prop-ok? 100
      (prop/for-all [state (gen/elements [nil :running :waiting :done])
                     said (gen/elements [::unlisted nil "ok" "it did not start"])
                     stopped? gen/boolean
                     listed? gen/boolean]
        (let [f (cond-> (assoc base :switch-restarted (if listed? #{"biogate"} #{"cap-execd"}))
                  state (assoc :switch-restarts {:state state :services (if (= said ::unlisted) {} {"biogate" said})})
                  stopped? (update :services conj {:scope :system :name "biogate" :stopped? true})
                  (not stopped?) (with-service :system "biogate" :exe old-bb))
              r (row f "system:biogate")
              {:keys [manual pending]} (stale/summary [r])]
          (if (and listed? (nil? said) (#{:running :waiting} state))
            (and (= [r] pending) (empty? manual) (string? (get-in r [:fix :pending])))
            (and (= [r] manual) (empty? pending)
                 (= (boolean (and listed? state (= said "it did not start")))
                    (str/includes? (get-in r [:fix :manual]) "it did not start")))))))]

   ["invariant: a stale varv-host is pending only when it recorded that it restarts itself, a fresh one is neither, and refresh never restarts it"
    (prop-ok? 100
      (prop/for-all [pid (gen/choose 600 603)
                     recorded (gen/elements [nil 600 601 602 603])
                     changed (gen/elements [500 999 1000 1001 2000])]
        (let [r (row (-> (varv-facts {"acp.clj" changed})
                         (update :procs conj (varv-proc pid 150 "-m" "varv.main" "super" "host"))
                         (assoc-in [:varv :host-follows] recorded)) "varv:host")]
          (and (not (auto? r))
               (= (:state r) (cond (<= changed 1000) :fresh (= pid recorded) :pending :else :stale))))))]

   ["invariant: refresh replaces a changed popup loop, asking once for the popup before it, and restarts no other varv-popup or script"
    (prop-ok? 100
      (prop/for-all [script (gen/elements ["/h/.local/bin/varv-popup" "/r/desktop/bin/varv-popup" "/h/.local/bin/view"])
                     args (gen/vector (gen/elements ["--warm" "--replace" "--shot"]) 0 4)
                     changed? gen/boolean]
        (let [r (row (update base :procs conj {:pid 77 :start-ms 1000 :argv (into ["snabb" script] args) :exe (str new-bb "/bin/snabb")
                                               :files {"desktop/bin/varv-popup" (if changed? 2000 500)}}) "script:77")
              [op pid argv] (get-in r [:fix :run])]
          (if (and changed? (some #{"--warm"} args) (str/ends-with? script "/varv-popup"))
            (and (= [:respawn 77] [op pid]) (= ["snabb" script] (take 2 argv))
                 (= 1 (count (filter #{"--replace"} argv))) (some #{"--warm"} argv))
            (not (auto? r))))))]

   ["invariant: crash-loop threshold and recent-exit guard on running and stopped services"
    (prop-ok? 40
      (prop/for-all [recent-n (gen/choose 0 6)
                     old-n (gen/choose 0 6)
                     stopped? gen/boolean
                     [disabled? gave-up?] (gen/elements [[false false] [true false] [true true]])]
        (let [now 2000000
              exits (concat (map #(hash-map :at (- now stale/crash-window-ms 1000 (* % 1000)) :reason "sig 6") (range old-n))
                            (map #(hash-map :at (- now (* (inc %) 1000)) :reason "sig 6") (range recent-n)))
              f (if stopped?
                  (-> (assoc base :now-ms now)
                      (update :services conj {:scope :home :name "svc-a" :stopped? true :disabled? disabled? :gave-up? gave-up? :exits exits}))
                  (-> (with-service (assoc base :now-ms now) :home "svc-a")
                      (update :services #(mapv (fn [s] (assoc s :exits exits)) %))))
              r (row f "home:svc-a")]
          (if stopped?
            (and (= :down (:state r))
                 (= (and (zero? recent-n) (or gave-up? (not disabled?))) (auto? r))
                 (or (not (auto? r)) (= [:herd-enable-start :home "svc-a"] (get-in r [:fix :run]))))
            (if (>= recent-n stale/crash-threshold)
              (and (= :down (:state r)) (not (auto? r)))
              (= :fresh (:state r)))))))]

   ["invariant: optional stopped services stay hidden unless disabled"
    (let [f (update base :services into
                    (for [n stale/optional-stopped-services]
                      {:scope :home :name n :stopped? true :disabled? false}))
          f-dis (update base :services conj {:scope :home :name (first stale/optional-stopped-services) :stopped? true :disabled? true})]
      (and (every? #(nil? (row f (str "home:" %))) stale/optional-stopped-services)
           (= :down (:state (row f-dis (str "home:" (first stale/optional-stopped-services)))))))]

   ["invariant: timestamps and stamps/verified-ms control freshness monotonically"
    (prop-ok? 30
      (prop/for-all [base-ms (gen/choose 1000 5000)
                     edit-ms (gen/choose 1000 9000)
                     stamp-ms (gen/choose 0 9000)]
        (let [expected-stale? (> edit-ms (max base-ms stamp-ms))
              f-sys (-> base (assoc-in [:system :generation-ms] base-ms)
                        (assoc-in [:system :verified-ms] stamp-ms) (assoc :config ["m.scm" edit-ms]))
              f-home (-> base (assoc-in [:home :generation-ms] base-ms)
                         (assoc-in [:home :verified-ms] stamp-ms) (assoc :home-config ["h.scm" edit-ms]))
              f-ext (-> base (assoc :extensions [{:name "vim" :src ["a.cljs" edit-ms] :built-ms base-ms}])
                        (assoc-in [:stamps "ext:vim"] stamp-ms))
              f-roder (-> (with-service base :system "roder" :exe (item "roder-0.1") :start base-ms)
                          (assoc-in [:sources "roder-config"] ["/etc/roder" edit-ms])
                          (assoc-in [:stamps "roder-config"] stamp-ms))]
          (and (= expected-stale? (stale? (row f-sys "system")))
               (= expected-stale? (stale? (row f-home "home")))
               (= expected-stale? (stale? (row f-ext "ext:vim")))
               (= expected-stale? (stale? (row f-roder "roder-config")))))))]

   ["varv reload policy: reloadable REPL-only ns hot-reloads; non-reloadable restarts Router and leaves Workers pending; orphans get killed"
    (let [f-hot (varv-facts {"heavy.clj" 2000})
          r-hot (row f-hot "varv:router") w-hot (row f-hot "varv:super-W9")
          f-state (update-in f-hot [:varv :reloadable] disj "heavy.clj")
          f-acp (varv-facts {"acp.clj" 2000})
          f-req (assoc-in f-acp [:varv :router-request] {:by "make refresh"})
          leftovers (filter #(str/starts-with? (:id %) "varv:leftover:") (stale/assess (varv-facts {})))]
      (and (= [:nrepl-reload "/c/router/repl.port" ['varv.heavy]] (get-in r-hot [:fix :run]))
           (= [:nrepl-reload "/c/super-W9/repl.port" ['varv.heavy]] (get-in w-hot [:fix :run]))
           (not (stale? (row (assoc-in f-hot [:stamps (get-in r-hot [:fix :stamp])] 3000) "varv:router")))
           (= :router-restart (first (get-in (row f-state "varv:router") [:fix :run])))
           (= :pending (:state (row f-acp "varv:controller")))
           (= :pending (:state (row f-acp "varv:super-W9")))
           (= :pending (:state (row f-req "varv:router")))
           (not (auto? (row f-req "varv:router")))
           (= #{"varv:leftover:500" "varv:leftover:501"} (set (map :id leftovers)))
           (= [:kill 500 1000] (get-in (first leftovers) [:fix :run]))
           (nil? (row f-hot "home:varv-super"))))]

   ["service restartable allowlist, segel Clojure-only reload, Tern in-place restart/reload, obs-collector, runtime-dir, names-apart and env-holder"
    (let [f-svc (with-service base :system "tailscaled" :exe old-bb)
          f-obs (assoc base :now-ms 1000000)
          f-segel (-> base
                      (update :procs conj {:pid 50 :start-ms 1000 :exe (str (str/replace (item "segel-0.1") "aaaa" "dddd") "/bin/segel")
                                           :argv ["/gnu/store/dddd-segel/bin/segel"] :files {}})
                      (assoc :segel {:running {:core "c1" :clj "j1"} :profile {:core "c1" :clj "j2"}}))
          f-tern (-> base (assoc :profile-bins {"tern" (str (item "tern-0.2") "/bin/tern")})
                     (update :procs conj {:pid 73 :start-ms 1000 :exe (str (item "tern-0.1") "/bin/tern") :argv ["tern"] :files {}})
                     (update :procs conj {:pid 74 :start-ms 1000 :exe (str (item "tern-0.2") "/bin/tern") :argv ["tern"] :files {}})
                     (update :closure conj (item "tern-0.2"))
                     (assoc :tern {73 {:pid 73 :varv "inbox"}
                                   74 {:pid 74 :init "/h/init.clj" :init-ms 6000 :config {:mtime 5000 :ok? true}}}))
          f-tern-fail (assoc-in f-tern [:tern 74 :config] {:mtime 6000 :ok? false :error "boom"})
          rt (fn [m] (assoc base :runtime (merge {:dir "/run/user/1" :size 1000e6 :used 100e6 :leftover-bytes 0 :leftover-count 0} m)))
          exits (collect/parse-exits "● Status:\n  Latest exits:\n    - 2026-12-03 11:22:05  sig 6\n    - 2026-12-03 11:23:15  sig 6\n")]
      (and (= [:herd :system "tailscaled"] (get-in (row f-svc "system:tailscaled") [:fix :run]))
           (= "babashka-1.0" (:running (row f-svc "system:tailscaled")))
           (= "babashka-1.1" (:current (row f-svc "system:tailscaled")))
           (= :fresh (:state (row (assoc f-obs :obs {:last-ms 940000}) "obs-collector")))
           (= [:herd :home "obs-collector"] (get-in (row (assoc f-obs :obs {:last-ms 700000}) "obs-collector") [:fix :run]))
           (= [:segel-reload] (get-in (row f-segel "segel") [:fix :run]))
           (not (stale? (row (assoc-in f-segel [:segel :running :clj] "j2") "segel")))
           (= [:tern-restart 73] (get-in (row f-tern "tern:73") [:fix :run]))
           (not (stale? (row f-tern "tern:74")))
           (= [:tern-reload 74] (get-in (row f-tern "tern-config:74") [:fix :run]))
           (and (stale? (row f-tern-fail "tern-config:74")) (not (auto? (row f-tern-fail "tern-config:74"))))
           (= [:bin "runtime-clean"] (get-in (row (rt {:leftover-bytes 380e6 :leftover-count 160}) "runtime-dir") [:fix :run]))
           (and (stale? (row (rt {:used 900e6}) "runtime-dir")) (not (auto? (row (rt {:used 900e6}) "runtime-dir"))))
           (= 2 (count exits)) (< (:at (first exits)) (:at (second exits)))
           (apply not= (stale/names-apart (item "kaj-0.1") (str/replace (item "kaj-0.1") "aaaa" "cccc")))
           (= ["kaj server" "Home Shepherd" "segel" nil nil]
              (map stale/env-holder [["/gnu/store/x-kaj/bin/kaj" "server"]
                                     ["guile" "/gnu/store/x-shepherd-for-home-1.0.9/bin/shepherd" "--silent"]
                                     ["/gnu/store/x-segel/bin/segel"]
                                     ["kaj" "status"]
                                     ["/gnu/store/x-segel/bin/segel" "ctl" "(segel.main/windows)"]]))
           (every? nil? (map #(row (update base :procs conj {:pid 9 :start-ms 1 :exe (str old-bb "/bin/claude")
                                                             :argv ["claude" "--system-prompt" "segel kaj server"]}) %)
                             ["segel" "kaj"]))
           (not (stale? (row (-> base
                                 (update :services conj {:scope :home :name "root" :pid 7 :command (str new-bb "/bin/shepherd --config " (item "shepherd.conf"))})
                                 (update :procs conj {:pid 7 :start-ms 1 :argv [(str new-bb "/bin/shepherd") "--config" (item "shepherd.conf")]}))
                             "home:root")))
           (let [kaj-cur (str (item "kaj-0.1") "/bin/kaj")
                 kaj-old (str (str/replace (item "kaj-0.1") "aaaa" "cccc") "/bin/kaj")
                 kaj-older (str (str/replace (item "kaj-0.1") "aaaa" "dddd") "/bin/kaj")
                 f-reloaded (fn [exe fallback]
                              (-> base
                                  (update :closure conj (item "kaj-0.1"))
                                  (assoc-in [:profile-bins "kaj"] kaj-cur)
                                  (update :procs conj {:pid 31 :start-ms 1 :exe exe
                                                       :argv ["kaj" "server" "--exec-reload" "38" "--fallback" fallback]})))]
             (and (not (stale? (row (f-reloaded kaj-cur kaj-old) "kaj")))
                  (stale? (row (f-reloaded kaj-old kaj-older) "kaj"))))))]

   ["runtime-clean takes only idle unheld dirs and keeps Chrome socket dirs"
    (let [d (str (fs/create-temp-dir {:prefix "rt-test"}))
          tmp (str d "/.flatpak/com.google.Chrome/tmp")
          old (- (System/currentTimeMillis) (* 2 runtime-dir/idle-ms))
          mk (fn [base n idle?]
               (let [p (str base "/" n)] (fs/create-dirs p) (spit (str p "/x") "abc")
                    (when idle? (fs/set-last-modified-time p (java.nio.file.attribute.FileTime/fromMillis old)))))]
      (mk tmp "roder-e2e1" true) (mk tmp "held-1" true) (mk tmp "fresh-1" false) (mk tmp "com.google.Chrome.AbC123" true)
      (let [l (runtime-dir/leftovers d "chrome --user-data-dir=/tmp/held-1/profile" (System/currentTimeMillis))]
        (fs/delete-tree d)
        (= #{["roder-e2e1" 3]}
           (set (map (juxt #(str (fs/file-name (:path %))) :bytes) l)))))]

   ["per-profile kaj rows reload default and named profiles independently, script-rows skips service children and names native binaries, system-herd-error surfaces, and parse-detailed-status handles running/stopped/timers"
    (let [kaj-cur (str (item "kaj-0.1") "/bin/kaj")
          kaj-old (str (str/replace (item "kaj-0.1") "aaaa" "cccc") "/bin/kaj")
          f-kaj (-> base
                    (update :closure conj (item "kaj-0.1"))
                    (assoc-in [:profile-bins "kaj"] kaj-cur)
                    (update :procs conj {:pid 30 :start-ms 1 :exe kaj-cur :argv [kaj-cur "server"]})
                    (update :procs conj {:pid 31 :start-ms 1 :exe kaj-old :argv [kaj-old "server"] :kaj-profile "drop"}))
          f-kids (-> base
                     (with-service :home "utkik")
                     (update :procs conj {:pid 101 :ppid 100 :start-ms 1000 :argv ["/r/projects/utkik/build/utkik-core"]
                                          :files {"projects/utkik/build/utkik-core" 500}})
                     (update :procs conj {:pid 102 :ppid 1 :start-ms 1000 :argv ["/r/projects/tool/bin/helper"]
                                          :files {"projects/tool/bin/helper" 500}}))
          f-herr (assoc base :system-herd-error "sudo: must be owned by uid 0")
          f-obs-dedup (-> (with-service (assoc base :now-ms 1000000 :obs {:last-ms 990000}) :home "obs-collector"))
          det (collect/parse-detailed-status
               (str "● Status of view:\n  It is running since 03:38:05 AM.\n  Main PID: 42\n  Command: /bin/view serve\n  Provides: view\n  Requires: dbus\n"
                    "● Status of builder-alert:\n  Timed service.\n  It is enabled.\n  Provides: builder-alert\n"
                    "● Status of oneshot-x:\n  It is stopped (one-shot).\n  Provides: oneshot-x\n"
                    "● Status of bad:\n  It is stopped.\n  It is disabled.\n  Provides: bad\n")
               :home (delay #{"bad"}))]
      (and (not (stale? (row f-kaj "kaj")))
           (stale? (row f-kaj "kaj:drop"))
           (= [:kaj-reload "drop"] (get-in (row f-kaj "kaj:drop") [:fix :run]))
           (nil? (row f-kids "script:101"))
           (= "helper" (:label (row f-kids "script:102")))
           (stale? (row f-herr "system:herd"))
           (nil? (row f-obs-dedup "obs-collector"))
           (= 2 (count (:services det)))
           (= #{42} (set (keep :pid (:services det))))
           (= #{"bad"} (set (map :name (filter :stopped? (:services det)))))
           (:gave-up? (first (filter :stopped? (:services det))))
           (= #{"view" "builder-alert" "oneshot-x" "bad"} (set (keys (:info det))))))]

   ["roder-config follows symlink target mtime for ~/.config/keybindings/remap.edn"
    (let [d (str (fs/create-temp-dir {:prefix "roder-sym"}))]
      (try
        (let [target (str d "/repo/remap.edn")
              link (str d "/home/me/.config/keybindings/remap.edn")]
          (fs/create-dirs (str d "/proc"))
          (fs/create-dirs (fs/parent target))
          (fs/create-dirs (fs/parent link))
          (spit target "{}")
          (fs/create-sym-link link target)
          (fs/set-last-modified-time target (java.nio.file.attribute.FileTime/fromMillis 9000))
          (let [f (collect/facts {:root d :repo (str d "/repo") :home "/home/me" :user "me"
                                  :herd (fn [_ & _] nil) :requisites (fn [_] [])})]
            (= 9000 (second (get-in f [:sources "roder-config"])))))
        (finally (fs/delete-tree d))))]])

(def fake (str (fs/create-temp-dir {:prefix "stale-test"})))
(def repo (str fake "/repo"))
(defn put! [p s] (fs/create-dirs (fs/parent p)) (spit p s))

(def gen-code
  "Namespaces 0..n-1 in lib or src, what the script (:script) and each of them
  loads and how, and the one edited after the daemon started (nil for none)."
  (gen/let [n (gen/choose 1 6)
            dirs (gen/vector (gen/elements ["lib" "src"]) n)
            loads (gen/vector (gen/vector (gen/tuple (gen/choose 0 (dec n)) (gen/elements [:ns :require :lazy])) 0 2) (inc n))
            edited (gen/one-of [(gen/return nil) (gen/choose 0 (dec n))])]
    {:dirs dirs :loads (vec (rest loads)) :script (first loads) :edited edited}))

(defn code-text [head loads]
  (let [n-of #(str "app.part-" (first %)) by (group-by second loads)]
    (str "(ns " head " (:require [clojure.string :as str]" (str/join (map #(str " [" (n-of %) " :as x]") (:ns by))) "))\n"
         (str/join (map #(str "(require '[" (n-of %) "])\n") (:require by)))
         (str/join (map #(str "(defn f [] ((requiring-resolve '" (n-of %) "/g)))\n") (:lazy by))))))

(defn reachable [{:keys [script loads]}]
  (loop [seen #{} todo (map first script)]
    (if-let [[x & more] (seq todo)]
      (if (seen x) (recur seen more) (recur (conj seen x) (concat more (map first (loads x)))))
      seen)))

(defn code-label [{:keys [edited script] :as code}]
  (cond (nil? edited) :unedited
        (not ((reachable code) edited)) :unloaded
        (some #(= edited (first %)) script) :direct
        :else :through-another))

(defn daemon-row
  "The row of a daemon that started at 1001000 ms and runs CODE from a checkout."
  [{:keys [dirs loads script edited]}]
  (let [root (str (fs/create-temp-dir {:prefix "stale-code"}))
        at! (fn [p ms] (fs/set-last-modified-time p (java.nio.file.attribute.FileTime/fromMillis ms)))
        script-file (str root "/repo/app/bin/daemon")]
    (try
      (put! (str root "/proc/stat") "btime 1000\n")
      (put! (str root "/proc/7/cmdline") (str/join "\u0000" ["snabb" "/repo/app/bin/daemon" "serve" ""]))
      (put! (str root "/proc/7/stat") (str "7 (x) S " (str/join " " (concat (repeat 18 "0") ["100" "0"]))))
      (put! script-file (str "#!/usr/bin/env snabb\n" (code-text "daemon" script)))
      (at! script-file 1000500)
      (dorun (map-indexed (fn [i dir]
                            (let [f (str root "/repo/app/" dir "/app/part_" i ".clj")]
                              (put! f (code-text (str "app.part-" i) (loads i)))
                              (at! f (if (= i edited) 1002000 1000500))))
                          dirs))
      (row (collect/facts {:root root :repo (str root "/repo") :home "/home/me" :user "me" :requisites (fn [_] [])
                           :herd (fn [scope & args]
                                   (when (= scope :home)
                                     (if (= ["status"] args) "Started:\n + daemon\n" "  Main PID: 7\n  Command: daemon serve\n")))})
           "home:daemon")
      (finally (fs/delete-tree root)))))

(defn herd-with-exits
  "herd for one stopped service that exited AGES seconds ago, oldest first. As
  Shepherd 1.0.9 does, -n N lists only the last N exits."
  [now ages]
  (fn [scope & args]
    (when (= scope :home)
      (if (= ["status"] args)
        "Stopped:\n - daemon\n"
        (let [n (parse-long (last args))
              fmt (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm:ss")
              line #(str "    - " (.format (java.time.LocalDateTime/ofInstant (java.time.Instant/ofEpochMilli (- now (* 1000 %))) (java.time.ZoneId/systemDefault)) fmt)
                         "  Process exited with code 1.\n")]
          (str "  It is stopped.\n  It is enabled.\n  Latest exits:\n" (str/join (map line (take-last n ages)))
               "\nRecent messages (use '-n' to view more or less):\n  It is disabled.\n"))))))

(def gen-disable-ops
  "What happened to a service before a refresh: Shepherd gave up on it, a person
  disabled or enabled it, or the same happened to another service."
  (gen/let [weights (gen/vector (gen/choose 1 6) 4)
            ops (gen/vector (gen/frequency (mapv vector weights (map gen/return [:gave-up :by-hand :enabled :other]))) 0 10)]
    ops))

(defn shepherd-lines [op]
  (case op
    :gave-up ["Service daemon (PID 7) exited with 1." "Service daemon has been disabled." "  (Respawning too fast.)"]
    :by-hand ["Disabled service daemon."]
    :enabled ["Enabled service daemon."]
    :other ["Disabled service daemon-two." "Service daemon-two has been disabled." "Enabled service daemon-two."]))

(def disable-seen (atom #{}))

(defn refresh-after
  "The row refresh sees for a stopped Home service NAME after OPS, its last exit an hour old."
  [name ops]
  (let [root (str (fs/create-temp-dir {:prefix "stale-disable"}))
        now (System/currentTimeMillis)
        disabled? (contains? #{:gave-up :by-hand} (last (remove #{:other} ops)))
        herd (herd-with-exits now [3600])]
    (try
      (put! (str root "/home/me/.local/state/shepherd/shepherd.log")
            (str/join (map #(str "2026-12-26 13:00:00 " (str/replace % "daemon" name) "\n") (mapcat shepherd-lines ops))))
      (row (assoc base :now-ms now
                  :services (collect/services
                             {:root root :home "/home/me"
                              :herd (fn [scope & args]
                                      (some-> (apply herd scope args)
                                              (str/replace "daemon" name)
                                              (str/replace-first "It is enabled" (if disabled? "It is disabled" "It is enabled"))))}))
           (str "home:" name))
      (finally (fs/delete-tree root)))))

(def code-seen (atom #{}))
(def fix-seen (atom #{}))

(def service-results
  [["a home daemon is stale exactly when a file its script loads, at any depth, changed after it started"
    (reached? 120 code-seen [:unedited :unloaded :direct :through-another]
      (prop/for-all [code gen-code]
        (let [label (code-label code) r (daemon-row code)]
          (swap! code-seen conj label)
          (if (#{:direct :through-another} label)
            (= [:herd :home "daemon"] (get-in r [:fix :run]))
            (= :fresh (:state r))))))]
   ["refresh starts a stopped service only when it did not exit in the last five minutes"
    (prop-ok? 60
      (prop/for-all [ages (gen/vector (gen/one-of [(gen/choose 1 240) (gen/choose 360 4000)]) 0 12)]
        (let [now (System/currentTimeMillis)
              services (collect/services {:herd (herd-with-exits now (sort > ages))})
              r (row (assoc base :now-ms now :services services) "home:daemon")]
          (and (= "stopped" (:running r)) (= (not-any? #(<= % 240) ages) (auto? r))))))]
   ["refresh never undoes herd disable, and still starts what Shepherd itself gave up on"
    (reached? 150 disable-seen [:by-hand :gave-up :enabled]
      (prop/for-all [ops gen-disable-ops]
        (let [last-op (or (last (remove #{:other} ops)) :enabled)]
          (swap! disable-seen conj last-op)
          (= (not= :by-hand last-op) (auto? (refresh-after "daemon" ops))))))]
   ["refresh never starts a service that waits for its owner's setup, however long ago it exited"
    (prop-ok? 30
      (prop/for-all [ops gen-disable-ops]
        (not (auto? (refresh-after "bio-ssh-agent" ops)))))]
   ["refresh starts a stopped Home service, and leaves a stale utkik or agy-server alone while an agy turn runs or utkik does not answer"
    (reached? 200 fix-seen [:started :no-answer :turn-held :restarted]
      (prop/for-all [name (gen/elements ["utkik" "agy-server" "view" "pipewire"])
                     gave-up? gen/boolean
                     stopped? gen/boolean
                     answered? (gen/frequency [[3 (gen/return true)] [1 (gen/return false)]])
                     threads (gen/vector (gen/tuple (gen/elements ["agy" "varv"]) (gen/elements ["working" "on-you" "quiet" "done"])) 0 5)]
        (let [text (str "1 need you  (agy 2)\n\nQUIET\n"
                        (str/join (map (fn [[source status]] (format "  %-10s %-6s %-8s agy working on it\n" "e74ce2f1" source status)) threads)))
              turn? (boolean (some (fn [[source status]] (and (= source "agy") (#{"working" "on-you"} status))) threads))
              f (assoc base :agy-turns (collect/agy-turns (when answered? text)))
              f (if stopped?
                  (update f :services conj {:scope :home :name name :stopped? true :disabled? gave-up? :gave-up? gave-up?})
                  (with-service f :home name :exe old-bb))
              r (row f (str "home:" name))
              runs-turns? (contains? #{"utkik" "agy-server"} name)
              [label run state] (cond stopped? [:started [:herd-enable-start :home name] :down]
                                      (and runs-turns? (not answered?)) [:no-answer nil :stale]
                                      (and runs-turns? turn?) [:turn-held nil :pending]
                                      :else [:restarted [:herd :home name] :stale])]
          (swap! fix-seen conj label)
          (and (= run (get-in r [:fix :run])) (= state (:state r))))))]])
(put! (str fake "/proc/stat") "cpu 1 2 3\nbtime 1000\n")
(defn proc! [pid argv ticks exe]
  (put! (str fake "/proc/" pid "/cmdline") (str (str/join "\u0000" argv) "\u0000"))
  (put! (str fake "/proc/" pid "/stat") (str pid " (x y) S " (str/join " " (concat (repeat 18 "0") [ticks "0"]))))
  (fs/create-sym-link (str fake "/proc/" pid "/exe") exe))
(put! (str repo "/desktop/bin/ext-reload") "")
(put! (str repo "/desktop/configs/sway/config") "")
(put! (str repo "/desktop/configs/sway/README.md") "")
(put! (str fake "/home/me/.config/sway/old") "")
(put! (str repo "/desktop/configs/antigravity/AGENTS.md") "")
(put! (str fake "/home/me/.gemini/config/AGENTS.md") "")
(put! (str repo "/desktop/bin/view") "")
(fs/set-last-modified-time (str repo "/desktop/bin/view") (java.nio.file.attribute.FileTime/fromMillis 1000500))
(proc! 41 ["snabb" "/repo/desktop/bin/ext-reload" "serve"] 100 (str new-bb "/bin/snabb"))
(proc! 42 ["snabb" "/repo/desktop/bin/view" "serve"] 100 (str new-bb "/bin/snabb"))
(proc! 43 [(str old-bb "/bin/snabb") "--version"] 100 (str old-bb "/bin/snabb"))
(proc! 44 [] 1 "/nonexistent")
(proc! 46 ["foot"] 100 "/gnu/bin/foot")
(proc! 47 ["/gnu/store/x-kaj/bin/kaj" "server"] 100 "/nonexistent")
(put! (str fake "/proc/47/environ") "HOME=/home/me\u0000PATH=/bin\u0000")
(proc! 48 ["guile" "/gnu/store/x-shepherd-for-home-1.0.9/bin/shepherd" "--silent"] 100 "/nonexistent")
(put! (str fake "/proc/48/environ") "HOME=/home/me\u0000SSL_CERT_FILE=/c.crt\u0000")
(proc! 50 ["/gnu/store/x-segel/bin/segel"] 100 "/nonexistent")
(put! (str fake "/proc/50/environ") "SSL_CERT_FILE=/c.crt\u0000")
(doseq [f ["desktop/lib/stale.clj" "desktop/configs/keybindings/leader.edn" "desktop/bin/keyleader"]]
  (put! (str repo "/" f) ""))
(def checkout (str fake "/projects/varv"))
(def varv-init (str fake "/home/me/.config/varv/init.clj"))
(put! (str checkout "/bb.edn") "{:paths [\"src\"]}")
(put! (str checkout "/bin/varv") "")
(fs/create-dirs (str fake "/home/me/.local/bin"))
(fs/create-sym-link (str fake "/home/me/.local/bin/varv") (str checkout "/bin/varv"))
(put! (str checkout "/src/varv/main.clj") "(ns varv.main (:require [varv.acp :as acp]))\n(defn web [] ((requiring-resolve 'varv.lazy/f)))")
(put! (str checkout "/src/varv/acp.clj") "(ns varv.acp \"Not varv.heavy.\")\n(def sessions (atom {}))")
(put! (str checkout "/src/varv/lazy.clj") "(ns varv.lazy)\n(defn f [] 1)")
(put! (str checkout "/src/varv/mcp.clj") "(ns varv.mcp)")
(put! (str checkout "/src/varv/heavy.clj") "(ns varv.heavy)\n(defn command [c] c)")
(put! varv-init "(ns varv.env (:require [varv.mcp]))\n(require '[clojure.string :as str]\n         [varv.lazy :as lazy])\n(def run (requiring-resolve 'varv.heavy/command))")
(proc! 49 ["snabb" "--config" (str checkout "/bb.edn") "-e" "(require '[babashka.nrepl.server :as srv])"] 100 (str new-bb "/bin/snabb"))
(put! (str fake "/proc/49/environ") "HOME=/home/me\u0000VARV_PORT_FILE=/home/me/.local/share/varv/conversations/router/repl.port\u0000")
(put! (str fake "/proc/49/status") "Name:\tbb\nPPid:\t46\n")
(put! (str fake "/super/restart-router") "{:by \"make refresh\"}")
(fs/create-dirs (str fake "/gnu/store/sys-1"))
(fs/create-dirs (str fake "/run"))
(put! (str fake "/run/switch-restarts.edn") "{:state :waiting :services {\"biogate\" nil}}")
(put! (str fake "/versions/host.edn") "{:name \"host\" :pid 4711}")
(fs/create-sym-link (str fake "/run/current-system") (str fake "/gnu/store/sys-1"))
(def herd
  {:home {["status"] "Started:\n + ext-reload\n + view\n + root\nStopped:\n - x\n"
          ["status" "ext-reload" "-n" "5"] "  Main PID: 41\n  Command: bb ext-reload serve\n"
          ["status" "view" "-n" "5"] "  Main PID: 42\n  Command: bb view serve\n"
          ["status" "root" "-n" "5"] "  It is started.\n"
          ["status" "x" "-n" "5"] "  It is stopped.\n  It is disabled.\n"}})
(def ctx {:root fake :repo repo :home "/home/me" :user "me" :stamps (str fake "/stamps") :super-dir (str fake "/super")
          :herd (fn [scope & args] (get-in herd [scope (vec args)]))
          :requisites (fn [_] [new-bb])})
(def facts (collect/facts ctx))
(def collected (stale/assess facts))
(defn crow [id] (some #(when (= id (:id %)) %) collected))

(def collect-results
  [["a process's start time comes from /proc/PID/stat and the boot time"
    (= 1001000 (:start-ms (some #(when (= 41 (:pid %)) %) (:procs facts))))]
   ["Shepherd services with a process and stopped/disabled ones are found; pid-less started ones are not"
    (let [svcs (:services facts)
          running (set (map :name (remove :stopped? svcs)))
          stopped (filter :stopped? svcs)]
      (and (= #{"ext-reload" "view"} running)
           (= 1 (count stopped)) (= "x" (:name (first stopped))) (:disabled? (first stopped))
           (= :down (:state (crow "home:x")))))]
   ["a service whose script changed after it started is stale; an older script is fresh"
    (and (stale? (crow "home:ext-reload"))
         (not (stale? (crow "home:view"))))]
   ["kernel threads, with no command line, are skipped"
    (not-any? #(= 44 (:pid %)) (:procs facts))]
   ["the services sudo may restart come from agent-control.scm"
    (contains? (collect/restartable root) "roder")]
   ["a repo config with no link in Home is linked by refresh; stow's README is not missed"
    (and (= ["desktop/configs/sway/config"] (filter #(str/includes? % "sway") (:missing (:links facts))))
         (not-any? #(str/includes? % "antigravity") (:missing (:links facts)))
         (= [:stow] (get-in (crow "links") [:fix :run])))]
   ["a pane parent's environ without SSL_CERT_FILE makes the ca-env row stale"
    (and (= #{[47 false] [48 true] [50 true]} (set (map (juxt :pid :ok?) (:ca-env facts))))
         (stale? (crow "ca-env")))]
   ["varv code is mapped to what loads it: requires, requiring-resolve and init.clj's requires"
    (let [{:keys [loads]} (:varv facts)
          f #(str checkout "/src/varv/" % ".clj")
          edn (str checkout "/bb.edn")]
      (and (= #{(f "main") (f "acp") (f "lazy") edn} (:acp loads) (:controller loads))
           (= #{(f "mcp") edn} (:mcp loads))
           (= #{(f "mcp") (f "lazy") (f "heavy") edn varv-init} (:repl loads))))]
   ["a namespace that keeps an atom is not reloadable; one of plain functions is"
    (let [{:keys [reloadable]} (:varv facts)]
      (and (reloadable (str checkout "/src/varv/heavy.clj")) (not (reloadable (str checkout "/src/varv/acp.clj")))))]
   ["a REPL's port file comes from its environment, a process's parent from its status"
    (and (= {49 "/home/me/.local/share/varv/conversations/router/repl.port"} (:ports (:varv facts)))
         (= 46 (:ppid (some #(when (= 49 (:pid %)) %) (:procs facts)))))]
   ["a Router restart that refresh asked for is read back"
    (= {:by "make refresh"} (:router-request (:varv facts)))]
   ["a host's own record of its pid, and how a switch's restarts went, are read back"
    (and (= 4711 (:host-follows (:varv facts)))
         (= {:state :waiting :services {"biogate" nil}} (:switch-restarts facts)))]
   ["a stamp written by refresh is read back"
    (do (collect/stamp! ctx "ext:vim") (contains? (collect/stamps ctx) "ext:vim"))]
   ["varv from its own checkout: the role reads its bb.edn, its code is named by absolute path"
    (and (= checkout (collect/varv-root ctx))
         (= :controller (stale/varv-role ["snabb" "-Xmx128m" "--config" (str checkout "/bb.edn") "-m" "varv.main" "super" "serve"]))
         (contains? (:src (:varv facts)) (str checkout "/src/varv/main.clj")))]
   ["with no ~/.local/bin/varv there is no varv code to map"
    (let [link (str fake "/home/me/.local/bin/varv")]
      (fs/delete link)
      (let [root (collect/varv-root ctx)
            v (collect/varv ctx [])]
        (fs/create-sym-link link (str checkout "/bin/varv"))
        (and (nil? root) (not-any? #(str/starts-with? % checkout) (keys (:src v))) (empty? (:controller (:loads v))))))]])

(fs/delete-tree fake)
(doseq [[label ok] (concat policy-results service-results collect-results)] (println (if ok "ok  " "FAIL") label))
(System/exit (if (every? second (concat policy-results service-results collect-results)) 0 1))
