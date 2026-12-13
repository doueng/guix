#!/usr/bin/env snabb
;; Tests desktop/build/greeter/greetd-start.scm, greetd's start (T444): a
;; remote reboot's token logs in once, and every other token (missing, used,
;; expired, from this boot or the future, malformed, a link, someone else's
;; to write) leaves the greeter.  The valid token is the one the root
;; helper's reboot request writes, so the two agree on its format.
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

(defn start!
  "Run greetd-start; {:config :log :exit}."
  [& args]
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

;; The valid token: the one a reboot request makes, in the boot before.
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

(fs/delete-tree dir)
(println (if (zero? @failures) "greetd-start: all passed" (str "greetd-start: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
