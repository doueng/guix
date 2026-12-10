#!/usr/bin/env snabb
;; desktop/bin's scripts run from a new skal in a Rex tab (T376).
;;
;;   bb desktop/build/home/session-path-test.bb
;;
;; A login's environment is /etc/profile then Home's setup-environment,
;; which greetd's ~/.profile sources before segel starts, so segel, Home Shepherd, Rex and
;; skal all inherit it. This takes it from the installed Home
;; (~/.guix-home), or GUIX_HOME_DIR's, such as a make build NAME=home result,
;; with HOME set to a throwaway Rex server's root, whose ~/.local/bin links to
;; yours (desktop/stow-home's links into desktop/bin). Then, in a tab of that
;; server, a skal with exactly that environment
;; - runs obs, a desktop/bin script, by name;
;; - runs a command that appeared in a PATH directory after it looked the name
;;   up and missed (no stale cache).
;; Needs make home after a change to the session env or to skal.
(require '[babashka.classpath :as cp]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(cp/add-classpath (str root "/desktop/build/rexdrive/src"))
(require '[rexdrive :as rd])

(def home-dir (or (System/getenv "GUIX_HOME_DIR") (str (fs/home) "/.guix-home")))

(defn session-env
  "The environment a login with HOME gets from /etc/profile and Home's setup-environment."
  [home]
  (let [{:keys [out]} (p/sh {:in ""} "env" "-i" (str "HOME=" home) (str "HOME_ENVIRONMENT=" home-dir)
                            (str (fs/which "bash")) "-c"
                            ". /etc/profile >/dev/null 2>&1; . \"$HOME_ENVIRONMENT/setup-environment\" >/dev/null 2>&1; unset HOME_ENVIRONMENT; env -0")]
    (into {} (keep #(let [[k v] (str/split % #"=" 2)] (when v [k v]))) (str/split out #"\u0000"))))

(def srv (rd/server!))
(def tmp (str (fs/create-temp-dir {:prefix "session-path-"})))

(def results
  (try
    (let [home (:root srv)
          _ (fs/create-dirs (fs/path home ".local"))
          _ (fs/create-sym-link (fs/path home ".local/bin") (fs/path (fs/home) ".local/bin"))
          env (assoc (session-env home) "TERM" "xterm-256color")
          path (str/split (get env "PATH" "") #":")
          later (str tmp "/bin")
          mk (str tmp "/mk")]
      (fs/create-dirs later)
      ;; mk, run by path, adds later-cmd to LATER. The screen waits look for
      ;; what the programs compute, never for text the steps type.
      (spit mk (str "#!/bin/sh\nprintf '#!/bin/sh\\necho later-$((40+2))\\n' > " later "/later-cmd\n"
                    "chmod +x " later "/later-cmd\necho made-$((1+1))\n"))
      (fs/set-posix-file-permissions mk "rwxr-xr-x")
      (into [{:name (str "Home's session PATH has ~/.local/bin (" home-dir ")")
              :ok (boolean (some #{(str home "/.local/bin")} path))
              :error (str "PATH=" (get env "PATH"))}]
            (rd/run-all! srv
                         [{:name "a new skal in a Rex tab runs obs, from desktop/bin" :timeout 20
                           :cmd ["skal"] :clear-env true :env env
                           :steps [[:fg "skal"] [:raw] [:type "obs"] [:key "enter"] [:screen "usage: obs "]]}
                          {:name "skal runs a command added to PATH after it missed it" :timeout 20
                           :cmd ["skal"] :clear-env true :env (assoc env "PATH" (str later ":" (get env "PATH")))
                           :steps [[:fg "skal"] [:raw] [:type "later-cmd"] [:key "enter"]
                                   [:screen "later-cmd: command not found"]
                                   [:type mk] [:key "enter"] [:screen "made-2"]
                                   [:type "later-cmd"] [:key "enter"] [:screen "later-42"]]}]
                         :parallel 2)))
    (finally (rd/stop! srv) (fs/delete-tree tmp))))

(def failures
  (count (remove (fn [r] (if (contains? r :steps)
                           (rd/report r)
                           (do (println (if (:ok r) "ok  " "FAIL") (:name r))
                               (when-not (:ok r) (println "    " (:error r)))
                               (:ok r))))
                 results)))
(println (str "session-path: " (if (zero? failures) "all passed" (str failures " failed"))))
(System/exit (if (zero? failures) 0 1))
