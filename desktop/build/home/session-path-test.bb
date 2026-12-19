#!/usr/bin/env snabb
(require '[babashka.classpath :as cp]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(cp/add-classpath (str root "/desktop/lib"))
(require '[mux])

(def home-dir (or (System/getenv "GUIX_HOME_DIR") (str (fs/home) "/.guix-home")))

(defn session-env [home]
  (let [{:keys [out]} (p/sh {:in ""} "env" "-i" (str "HOME=" home) (str "HOME_ENVIRONMENT=" home-dir)
                            (str (fs/which "bash")) "-c"
                            ". /etc/profile >/dev/null 2>&1; . \"$HOME_ENVIRONMENT/setup-environment\" >/dev/null 2>&1; unset HOME_ENVIRONMENT; env -0")]
    (into {} (keep #(let [[k v] (str/split % #"=" 2)] (when v [k v]))) (str/split out #"\u0000"))))

(def tmp (str (fs/create-temp-dir {:prefix "session-path-"})))
(def rt (str tmp "/run"))
(def khome (str tmp "/home"))
(def ksock (str rt "/kaj/kaj.sock"))
(def failures (atom 0))

(defn check [what ok & [detail]]
  (println (if ok "ok  " "FAIL") what)
  (when-not ok
    (swap! failures inc)
    (when detail (println "    " detail))))

(doseq [d [rt khome (str khome "/.local") (str tmp "/bin")]] (fs/create-dirs d))
(fs/create-sym-link (fs/path khome ".local/bin") (fs/path (fs/home) ".local/bin"))

(def env (assoc (session-env khome)
                "TERM" "xterm-256color"
                "XDG_RUNTIME_DIR" rt
                "KAJ_SOCKET" ksock
                "WAYLAND_DISPLAY" "" "SGTG2_SOCKET" "" "SEGEL_SOCKET" ""))
(def later (str tmp "/bin"))
(def mk (str tmp "/mk"))
(spit mk (str "#!/bin/sh\nprintf '#!/bin/sh\\necho later-$((40+2))\\n' > " later "/later-cmd\n"
              "chmod +x " later "/later-cmd\necho made-$((1+1))\n"))
(fs/set-posix-file-permissions mk "rwxr-xr-x")

(let [path (str/split (get env "PATH" "") #":")]
  (check (str "Home's session PATH has ~/.local/bin (" home-dir ")")
         (boolean (some #{(str khome "/.local/bin")} path))
         (str "PATH=" (get env "PATH"))))

(def kenv (assoc env "PATH" (str later ":" (get env "PATH"))))
(def kproc (p/process ["kaj" "server"] {:env kenv :out :discard :err :discard}))

(defn kctl [& args]
  (let [r (apply p/sh {:env kenv :continue true} "kaj" "ctl" args)]
    (when (zero? (:exit r))
      (if (= "read" (first args)) (:out r) (json/parse-string (:out r) true)))))

(defn wait-screen [pane needle]
  (let [end (+ (System/currentTimeMillis) 20000)]
    (loop []
      (let [s (str (kctl "read" (str pane)))]
        (cond (str/includes? s needle) true
              (< (System/currentTimeMillis) end) (do (Thread/sleep 50) (recur)) ; test-hygiene: ok, poll live kaj pane output
              :else false)))))

(try
  (loop [i 0]
    (when (and (< i 80) (not (kctl "status")))
      (Thread/sleep 50) ; test-hygiene: ok, poll live kaj server startup
      (recur (inc i))))
  (let [pane (:id (first (:tabs (kctl "status"))))]
    (kctl "input" (str pane) (mux/b64 "obs\r"))
    (check "a new skal in a Kaj tab runs obs, from desktop/bin"
           (wait-screen pane "usage: obs "))
    (kctl "input" (str pane) (mux/b64 "later-cmd\r"))
    (let [missed (wait-screen pane "later-cmd: command not found")
          _ (kctl "input" (str pane) (mux/b64 (str mk "\r")))
          made (wait-screen pane "made-2")
          _ (kctl "input" (str pane) (mux/b64 "later-cmd\r"))
          ran (wait-screen pane "later-42")]
      (check "skal runs a command added to PATH after it missed it" (and missed made ran))))
  (finally
    (p/destroy-tree kproc)
    (deref kproc 3000 nil)
    (fs/delete-tree tmp)))

(println (str "session-path: " (if (zero? @failures) "all passed" (str @failures " failed"))))
(System/exit (if (zero? @failures) 0 1))
