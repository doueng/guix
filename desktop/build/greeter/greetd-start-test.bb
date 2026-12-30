#!/usr/bin/env snabb
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def here (fs/parent (fs/absolutize *file*)))
(def script (str (fs/path here "greetd-start.scm")))
(load-file (str (fs/path here ".." "root-helper" "built.clj")))
(def root-helper (root-helper.built/binary))
(def guile (or (some-> (fs/which "guile") str) "/run/current-system/profile/bin/guile"))
(def uid (str/trim (:out (p/sh "id" "-u"))))
(def failures (atom 0))
(def boot-before "0b1e5f0a-1111-2222-3333-444455556666")
(def boot-after "7c2d9e1b-aaaa-bbbb-cccc-ddddeeeeffff")
(def base "[terminal]\nvt = 7\n[default_session]\nuser = \"greeter\"\ncommand = \"/greeter\"\n")
(def session "env SEGEL_LOCK_ON_START=1 /gnu/store/x-segel/bin/segel-session")

(defn check! [ok? what & [detail]]
  (println (str (if ok? "  ok   " "  FAIL ") what (when (and detail (not ok?)) (str " - " detail))))
  (when-not ok? (swap! failures inc)))

(defn put [f s] (fs/create-dirs (fs/parent f)) (spit f s) f)

(def dir (str (fs/create-temp-dir {:prefix "greetd-start-test-"})))
(def token (str dir "/var/lib/remote-reboot/autologin"))
(put (str dir "/proc/sys/kernel/random/boot_id") (str boot-after "\n"))
(put (str dir "/base.toml") base)

(defn token! [s]
  (put token s)
  (fs/set-posix-file-permissions token "rw-------"))

(defn now [] (quot (System/currentTimeMillis) 1000))

(defn start! [& args]
  (let [out (str dir "/greetd.toml")
        _ (fs/delete-if-exists out)
        {:keys [exit out err]} (apply p/sh guile "--no-auto-compile" script
                                      "--root" dir "--base" (str dir "/base.toml") "--out" (str dir "/greetd.toml")
                                      "--token" token "--max-age" "900" "--user" "engstrand" "--command" session
                                      args)]
    {:exit exit :log (str out err)
     :config (when (fs/exists? (str dir "/greetd.toml")) (slurp (str dir "/greetd.toml")))}))

(defn logs-in? [{:keys [config]}] (boolean (and config (str/includes? config "[initial_session]"))))

(defn greeter-only [what r]
  (check! (and (zero? (:exit r)) (= base (:config r))) (str what ": the greeter, config unchanged") (:log r))
  (check! (not (fs/exists? token)) (str what ": the token is gone")))

(let [rh (str dir "/rh")]
  (put (str rh "/proc/sys/kernel/random/boot_id") (str boot-before "\n"))
  (put (str rh "/run/root-helper/requests/reboot") "")
  (p/sh root-helper "--once" "--root" rh "--uid" uid "--reboot-command" (str (fs/which "true")))
  (def armed (slurp (str rh "/var/lib/remote-reboot/autologin"))))

(greeter-only "no token" (start!))

(token! armed)
(let [r (start!)]
  (check! (logs-in? r) "a fresh token from the last boot logs in" (:log r))
  (check! (str/starts-with? (:config r) base) "the greeter stays the default session after it")
  (check! (str/includes? (:config r) (str "[initial_session]\nuser = \"engstrand\"\ncommand = \"" session "\"\n"))
          "as the user, with the locking session command" (:config r))
  (check! (not (fs/exists? token)) "the token is used up")
  (check! (= "600" (str/trim (:out (p/sh "stat" "-c" "%a" (str dir "/greetd.toml")))))
          "the config is root's alone"))

(greeter-only "the same token again (reused)" (start!))

(token! (str (- (now) 901) " " boot-before "\n"))
(greeter-only "expired (901 s old)" (start!))

(token! (str (- (now) 30) " " boot-after "\n"))
(greeter-only "from this boot (the reboot failed)" (start!))

(token! (str (+ (now) 3600) " " boot-before "\n"))
(greeter-only "from the future" (start!))

(token! "yes please\n")
(greeter-only "malformed" (start!))

(token! (str (now) " " boot-before "\n"))
(fs/set-posix-file-permissions token "rw-rw-rw-")
(greeter-only "writable by others" (start!))

(let [real (put (str dir "/elsewhere") (str (now) " " boot-before "\n"))]
  (fs/create-sym-link token real)
  (greeter-only "a link" (start!))
  (check! (fs/exists? real) "a link's target is left alone"))

(token! armed)
(greeter-only "--autologin off" (start! "--autologin" "off"))

(token! (str (now) " " boot-before "\n"))
(let [t0 (System/currentTimeMillis)
      r (start! "--ready-command" "/bin/false" "--ready-timeout" "1")]
  (check! (logs-in? r) "Tailscale not up in time: logs in anyway" (:log r))
  (check! (str/includes? (:log r) "not ready after") "and says so" (:log r))
  (check! (>= (- (System/currentTimeMillis) t0) 1000) "after waiting"))

(token! (str (now) " " boot-before "\n"))
(let [ran (str dir "/greetd-argv")
      fake (put (str dir "/greetd") (str "#!/bin/sh\necho \"$@\" > " ran "\n"))]
  (fs/set-posix-file-permissions fake "rwx------")
  (let [r (start! "--ready-command" "/bin/true" "--" fake)]
    (check! (logs-in? r) "Tailscale up: logs in" (:log r))
    (check! (= (str "-c " dir "/greetd.toml") (some-> (fs/exists? ran) (and (str/trim (slurp ran)))))
            "then execs greetd on the config" (:log r)))
  (fs/delete-if-exists ran)
  (let [{:keys [exit out err]} (p/sh guile "--no-auto-compile" script "--root" dir "--base" (str dir "/base.toml")
                                     "--out" (str dir "/no/such/dir/greetd.toml") "--token" token "--user" "engstrand"
                                     "--command" session "--" fake)]
    (check! (= (str "-c " dir "/base.toml") (some-> (fs/exists? ran) (and (str/trim (slurp ran)))))
            "a config it cannot write still starts greetd, on the greeter alone" (str exit out err))))

;; Every state the two token files can be in together, against what a login needs.
(def token-kinds
  {:absent nil
   :fresh {}
   :near-max {:age :near-max}
   :other-boot {:other-boot? true}
   :expired {:age :past-max}
   :future {:age -30}
   :malformed {:text "yes please\n"}
   :writable {:perms "rw--w----"}
   :link {:link? true}
   :directory {:dir? true}})

(defn lay-token! [root f boot max-age {:keys [other-boot? age text perms link? dir?]}]
  ;; 15 s below the limit leaves a loaded machine time to start guile.
  (let [age (case age :past-max (inc max-age) :near-max (- max-age 15) nil 0 age)
        text (or text (str (- (now) age) " " (if other-boot? (if (= boot boot-after) boot-before boot-after) boot) "\n"))]
    (cond
      dir? (put (str f "/inside") "x")
      link? (do (fs/create-dirs (fs/parent f))
                (fs/create-sym-link f (put (str root "/target" (hash f)) text)))
      :else (do (put f text) (fs/set-posix-file-permissions f (or perms "rw-------"))))))

(def boot-ids
  {:readable #(put % (str boot-after "\n"))
   :missing (fn [_])
   :empty #(put % "\n")
   :unreadable #(put (str % "/inside") "x")})

(defn both-tokens! [reboot login autologin boot-id]
  (let [root (str (fs/create-temp-dir {:prefix "greetd-start-both-"}))
        reboot-file (str root "/var/lib/remote-reboot/autologin")
        login-file (str root "/var/lib/remote-reboot/login")
        runfile (put (str root "/run/greetd.run") "")
        probe (put (str root "/ready") (str "#!/bin/sh\n: > " root "/waited\n"))
        start (fn []
                (fs/delete-if-exists (str root "/waited"))
                (let [r (p/sh guile "--no-auto-compile" script "--root" root
                              "--base" (str dir "/base.toml") "--out" (str root "/greetd.toml")
                              "--token" reboot-file "--max-age" "900"
                              "--login-token" login-file "--login-max-age" "60"
                              "--autologin" autologin "--user" "engstrand" "--command" session
                              "--ready-command" probe)]
                  {:exit (:exit r)
                   :config (slurp (str root "/greetd.toml"))
                   :waited? (fs/exists? (str root "/waited"))
                   :runfile? (fs/exists? runfile)
                   :left (set (keep (fn [[k f]] (when (fs/exists? f {:nofollow-links true}) k))
                                    {:reboot reboot-file :login login-file}))}))]
    (fs/set-posix-file-permissions probe "rwx------")
    ((boot-ids boot-id) (str root "/proc/sys/kernel/random/boot_id"))
    (some->> (token-kinds reboot) (lay-token! root reboot-file boot-before 900))
    (some->> (token-kinds login) (lay-token! root login-file boot-after 60))
    (let [first-start (start)
          _ (put runfile "")
          again (start)]
      (fs/delete-tree root)
      [first-start again])))

(defn expected [reboot login autologin boot-id]
  (let [on? (= "on" autologin)
        valid? (if (= :readable boot-id) #{:fresh :near-max} #{})
        in? (and on? (or (valid? reboot) (valid? login)))
        left (set (keep (fn [[k kind]] (when (= :directory kind) k)) {:reboot reboot :login login}))
        greeter {:exit 0 :config base :waited? false :runfile? true :left left}]
    [(if in?
       {:exit 0
        :config (str base "[initial_session]\nuser = \"engstrand\"\ncommand = \"" session "\"\n")
        :waited? (not (valid? login))
        ;; greetd ignores [initial_session] while its runfile exists.
        :runfile? false
        :left left}
       greeter)
     greeter]))

(let [cases (for [reboot (keys token-kinds) login (keys token-kinds) autologin ["on" "off"]
                  boot-id (if (every? #{:fresh :near-max :other-boot} [reboot login]) (keys boot-ids) [:readable])]
              [reboot login autologin boot-id])
      wrong (->> (partition-all 8 cases)
                 (mapcat (fn [batch] (mapv deref (mapv #(future [% (apply both-tokens! %) (apply expected %)]) batch))))
                 (remove (fn [[_ got want]] (= got want)))
                 vec)]
  (check! (empty? wrong)
          (str (count cases) " states of the two tokens and the boot id: only a valid one logs in, once, and only a reboot waits for Tailscale")
          (str/join "\n" (map pr-str (take 3 wrong)))))

(fs/delete-tree dir)
(println (if (zero? @failures) "greetd-start: all passed" (str "greetd-start: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
