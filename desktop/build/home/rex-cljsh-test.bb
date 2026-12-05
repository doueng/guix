#!/usr/bin/env bb
;; desktop/build/home/rex-cljsh.bash_profile against a throwaway Rex server
;; with its own HOME and socket (T328): a tab that names no shell, as the Rex
;; phone app's, rex new's and rex api's do, runs cljsh and closes when cljsh
;; exits; a cljsh that fails as it starts, or is missing, leaves bash with a
;; message instead of a dead tab; a login bash Rex runs a program through, as
;; after a named shell exits, stays bash.
;;
;;   bb desktop/build/home/rex-cljsh-test.bb [--live [BASH_PROFILE]]
;;
;; --live tests the installed Home instead: its ~/.bash_profile, or the built
;; BASH_PROFILE, with ~/.profile, ~/.bashrc and ~/.guix-home linked into the
;; throwaway HOME (needs make home).
;; desktop/build/ghostty-rex's bb verify:shell checks the same through the
;; client on the hidden display.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(def fragment (str root "/desktop/build/home/rex-cljsh.bash_profile"))
(def live? (some #{"--live"} *command-line-args*))
(def live-profile (or (second (drop-while #(not= "--live" %) *command-line-args*))
                      (str (fs/path (fs/home) ".bash_profile"))))
(def rex (or (System/getenv "REXMUX_REX") (str (fs/which "rex"))))
(def cljsh-dir (str (fs/parent (fs/which "cljsh"))))
(def failures (atom 0))

(defn check [name ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") name (when detail (str " - " detail))))
  ok)

(defn wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 200) (recur (+ t 200))))))

(defn home!
  "HOME's login profile: the installed one with --live, else PATH (with
  STUBS first, where a stand-in cljsh can shadow the real one, and the Home
  profile's bin unless WITHOUT-CLJSH) then the fragment."
  [home {:keys [stubs without-cljsh]}]
  (if live?
    (do (fs/create-sym-link (fs/path home ".bash_profile") (fs/absolutize live-profile))
        (doseq [f [".profile" ".bashrc" ".guix-home"]]
          (fs/create-sym-link (fs/path home f) (fs/path (fs/home) f))))
    (spit (str home "/.bash_profile")
          (str "export PATH=" (when stubs (str stubs ":"))
               (if without-cljsh "/run/current-system/profile/bin" (str cljsh-dir ":$PATH")) "\n"
               (slurp fragment)))))

(defn with-server
  "Call F with a rex CLI function on a throwaway server whose HOME has OPTS's
  profile; stop and remove it after."
  [opts f]
  (let [d (str (fs/create-temp-dir {:prefix "rex-cljsh-test-"}))
        sock (str "unix://" d "/run/rex.sock")
        env {"HOME" d "XDG_RUNTIME_DIR" (str d "/run") "XDG_CONFIG_HOME" (str d "/config")
             "XDG_STATE_HOME" (str d "/state") "XDG_DATA_HOME" (str d "/data") "PATH" (System/getenv "PATH")
             "TERM" "xterm-256color"}
        _ (fs/create-dirs (str d "/run"))
        ;; Home's ~/.profile (--live) would start a Home Shepherd and its
        ;; services for this HOME, which hold the tab's terminal open.
        _ (spit (str d "/run/on-first-login-executed") "")
        _ (spit (str d "/init.lua") "")
        _ (home! d opts)
        srv (p/process {:env env :out (str d "/server.log") :err :out}
                       rex "server" "run" "--listen" sock "--state-dir" (str d "/state/srv")
                       "--restore=false" "--config" (str d "/init.lua"))
        rx (fn [& args] (apply p/sh {:env env} rex "--autostart=false" "-S" sock args))]
    (try
      (wait-for 10000 #(zero? (:exit (rx "server" "status"))))
      (f rx)
      (finally (rx "server" "stop") (p/destroy-tree srv) (deref srv 5000 nil) (fs/delete-tree d)))))

(defn new-tab
  "A session made by rex new with ARGS, as the phone app makes a tab: no
  shell. Returns its block."
  [rx & args]
  (let [{:keys [out err]} (apply rx "new" "t" "--json" args)]
    (or (re-find #"block:[0-9a-f-]+" out) (throw (ex-info (str "rex new: " err) {})))))

(defn program
  "BLOCK's foreground program as a person names it: its argv0 without a
  login shell's dash, so cljsh (Rex's name for it is fbb)."
  [rx block]
  (some-> (:out (rx "block" "call" "process" "--block" block)) not-empty (json/parse-string true)
          (get-in [:foreground :argv0]) (str/replace #"^-" "") fs/file-name str))

(defn screen [rx block] (str (:out (rx "capture" "-s" "t" "-b" block "--trim"))))
(defn type! [rx block text] (rx "block" "call" "write" "--block" block (json/generate-string {:data text})))
(defn gone? [rx block] (not (str/includes? (str (:out (rx "block" "ls"))) (subs block (- (count block) 6)))))

(println (str "rex-cljsh: " (if live? live-profile fragment)))

(with-server {}
  (fn [rx]
    (let [b (new-tab rx)]
      (check "a tab that names no shell runs cljsh" (wait-for 15000 #(= "cljsh" (program rx b))) (program rx b))
      (type! rx b "exit\r")
      (check "exiting cljsh closes the tab, with no bash left over" (wait-for 10000 #(gone? rx b)) (program rx b)))
    ;; A login bash Rex runs a program through: here bash -l itself, as the
    ;; login bash Rex falls back to after a named shell such as cljsh exits.
    (let [b (new-tab rx "--" "bash" "-l")]
      (check "a bash Rex runs a program through stays bash"
             (and (wait-for 10000 #(= "bash" (program rx b))) (do (Thread/sleep 3000) (= "bash" (program rx b))))
             (program rx b)))))

(when-not live?
  (let [stubs (str (fs/create-temp-dir {:prefix "rex-cljsh-stub-"}))]
    (spit (str stubs "/cljsh") "#!/bin/sh\necho cljsh stand-in failed >&2\nexit 3\n")
    (fs/set-posix-file-permissions (str stubs "/cljsh") "rwxr-xr-x")
    (try
      (with-server {:stubs stubs}
        (fn [rx]
          (let [b (new-tab rx)
                ok (wait-for 10000 #(str/includes? (screen rx b) "cljsh exited 3 as it started, so this tab runs bash"))]
            (check "a cljsh that fails as it starts leaves bash and says why"
                   (and ok (wait-for 5000 #(= "bash" (program rx b)))) (pr-str (screen rx b))))))
      (finally (fs/delete-tree stubs))))
  (with-server {:without-cljsh true}
    (fn [rx]
      (let [b (new-tab rx)]
        (check "a missing cljsh leaves bash and says why"
               (and (wait-for 10000 #(str/includes? (screen rx b) "cljsh is not on PATH, so this tab runs bash"))
                    (= "bash" (program rx b)))
               (pr-str (screen rx b)))))))

(println (str "rex-cljsh: " (if (zero? @failures) "all passed" (str @failures " failed"))))
(System/exit (if (zero? @failures) 0 1))
