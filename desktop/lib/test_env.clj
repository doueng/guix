(ns test-env
  "One isolated environment for tests and Workers that start desktop daemons.
  Tests have leaked into the live session again and again: a test segel told
  the live roder its focus, a sway unlinked the session's wayland socket, a test
  factd wrote the live rings. Each came from an ambient default
  (the inherited WAYLAND_DISPLAY, /run/roder.sock, $XDG_RUNTIME_DIR/...). `isolate`
  points every such variable into a scratch runtime dir instead.

  Flatpak Chrome is the exception: flatpak-portal and the document portal live in
  the session's runtime dir, so Chrome must keep the session XDG_RUNTIME_DIR and
  reach the test compositor through an absolute WAYLAND_DISPLAY (`flatpak-env`)."
  (:require [babashka.fs :as fs] [clojure.string :as str] [session]))

(def socket-vars
  "Variables that name a daemon's socket, and the socket's name in the scratch dir."
  {"RODER_SOCKET" "roder.sock" "SEGEL_SOCKET" "segel.sock" "SEGEL_LISTEN_SOCKET" "segel-listen.sock"
   "KAJ_SOCKET" "kaj/kaj.sock" "SWAYSOCK" "sway.sock"})

(def dir-vars
  "Variables that name a daemon's runtime dir, and the dir's name in the scratch dir."
  {"VIRKE_FACTS_RUNTIME_DIR" "virke-facts" "OBS_RUNTIME_DIR" "obs" "CHROME_DEVTOOLS_DIR" "chrome-devtools"})

(def display-vars
  "Variables that would connect a client to the live compositor; isolate drops them
  so a client the test forgets to point at its own display fails instead."
  ["WAYLAND_DISPLAY" "WAYLAND_SOCKET" "DISPLAY"])

;; sun_path is 108 bytes with its NUL; a longer path fails only at bind time,
;; deep inside the daemon, so scratch! refuses it up front.
(def max-socket-path 107)

(defn scratch!
  "Create a fresh scratch tree under the temp dir: {:root :runtime}, the runtime
  dir mode 0700 like a logind one (libwayland and kaj refuse looser ones)."
  [prefix]
  (let [root (str (fs/create-temp-dir {:prefix (str prefix "-")}))
        runtime (str root "/run")
        te {:root root :runtime runtime}]
    (fs/create-dirs runtime)
    (fs/set-posix-file-permissions runtime "rwx------")
    (doseq [[_ rel] socket-vars :let [p (str runtime "/" rel)]]
      (when (> (count (.getBytes p "UTF-8")) max-socket-path)
        (fs/delete-tree root)
        (throw (ex-info (str "socket path over " max-socket-path " bytes: " p) {:path p}))))
    te))

(defn path
  "The scratch path a socket or dir variable VAR names in TE."
  [{:keys [runtime]} var]
  (str runtime "/" (or (socket-vars var) (dir-vars var)
                         (throw (ex-info (str "not a test-env variable: " var) {:var var})))))

(defn isolate
  "BASE env (a map) with every socket and runtime-dir variable pointed into TE and
  the live display variables removed. Pass the result as a process's whole env,
  not :extra-env, which cannot remove a variable."
  [base te]
  (-> (apply dissoc base display-vars)
      (assoc "XDG_RUNTIME_DIR" (:runtime te))
      (into (for [v (concat (keys socket-vars) (keys dir-vars))] [v (path te v)]))))

(defn session-runtime-dir
  "The login session's runtime dir for flatpak-env, read before any isolate."
  []
  (session/runtime-dir))

(defn flatpak-env
  "Env for flatpak Chrome shown on a test compositor: SESSION-RUNTIME (where the
  portals run) as XDG_RUNTIME_DIR, and DISPLAY, a wayland socket name in TE's
  runtime dir or an absolute path, as an absolute WAYLAND_DISPLAY. A relative name
  would resolve against the session dir and land on the live compositor."
  [te session-runtime display]
  (let [sock (if (str/starts-with? display "/") display (str (:runtime te) "/" display))]
    (when (= (str (fs/normalize session-runtime)) (str (fs/normalize (:runtime te))))
      (throw (ex-info "flatpak-env needs the session runtime dir, not the scratch one" {:runtime session-runtime})))
    {"XDG_RUNTIME_DIR" session-runtime "WAYLAND_DISPLAY" (str (fs/normalize sock))}))

(defn cleanup! [te] (fs/delete-tree (:root te)))
