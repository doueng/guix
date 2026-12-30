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
  (:require [babashka.fs :as fs] [babashka.process :as p] [clojure.string :as str] [session]))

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

(def patience-ms
  "How long eventually waits. One bound for every test, far past what a loaded
  laptop needs: load then moves when a check passes, never whether it does, and
  only a real failure costs the wait."
  60000)

(defn eventually
  "The first truthy value of (F), polled until PATIENCE-MS pass, else nil."
  ([f] (eventually f patience-ms 50))
  ([f ms] (eventually f ms 50))
  ([f ms poll-ms]
   (let [end (+ (System/nanoTime) (* ms 1000000))]
     (loop []
       (or (f)
           (when (neg? (- (System/nanoTime) end))
             (Thread/sleep poll-ms)
             (recur)))))))

(defn stop!
  "Kill PROC (a babashka process) with its descendants and wait until all are
  gone, with SIGKILL for those that outlast GRACE-MS. One still running writes
  into the scratch dir while delete-tree empties it, which then throws."
  [proc & [grace-ms]]
  (let [h (.toHandle (:proc proc))
        ;; Listed first: a child whose parent died is no longer a descendant.
        tree (cons h (try (vec (iterator-seq (.iterator (.descendants h)))) (catch Exception _ nil)))]
    (p/destroy-tree proc)
    (or (eventually (fn [] (not-any? #(.isAlive %) tree)) (or grace-ms 5000))
        (do (run! #(.destroyForcibly %) tree)
            (eventually (fn [] (not-any? #(.isAlive %) tree)))))))

(defn free-port
  "A TCP port the kernel had free on loopback. A fixed or guessed one collides
  with another Worker's run of the same test, or with a live service."
  []
  (with-open [s (java.net.ServerSocket. 0 1 (java.net.InetAddress/getLoopbackAddress))]
    (.getLocalPort s)))

(defn listening?
  "Whether a daemon accepts on the unix socket at PATH. The file appears at bind,
  before listen, so a test that waits for the file alone can still be refused."
  [path]
  (try (with-open [_ (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of (str path)))] true)
       (catch java.io.IOException _ false)))

(defn portal-service?
  "A second xdg-document-portal on a test D-Bus steals and unmounts the user's
  live /run/user/<uid>/doc FUSE mount."
  [file-name]
  (boolean (re-matches #"org\.freedesktop\.(impl\.)?portal\..*\.service" file-name)))

(defn- session-dbus-services []
  (let [dirs (str/split (or (System/getenv "XDG_DATA_DIRS") "/usr/local/share:/usr/share") #":")]
    (reduce (fn [m f] (let [n (str (fs/file-name f))] (if (contains? m n) m (assoc m n (str f)))))
            (sorted-map)
            (for [d dirs, :let [sd (fs/path d "dbus-1" "services")] :when (fs/directory? sd)
                  f (sort (fs/list-dir sd)) :when (str/ends-with? (str f) ".service")]
              f))))

(defn write-portal-free-dbus-config!
  "Write a portal-free D-Bus session.conf under DIR/dbus/session.conf and return
  its path. Excludes all org.freedesktop.(impl.)?portal.*.service files so a test
  bus can never activate xdg-document-portal. Pass {:flatpak-portal? true} to keep
  only org.freedesktop.portal.Flatpak.service (needed by Flatpak sub-sandboxes
  running with --no-documents-portal)."
  [dir & [{:keys [flatpak-portal?]}]]
  (let [services (str dir "/dbus/services")
        config (str dir "/dbus/session.conf")
        keep? (fn [n] (or (not (portal-service? n))
                          (and flatpak-portal? (= n "org.freedesktop.portal.Flatpak.service"))))]
    (fs/delete-tree services)
    (fs/create-dirs services)
    (doseq [[n f] (session-dbus-services) :when (keep? n)]
      (fs/create-sym-link (fs/path services n) f))
    (spit config
          (str "<!DOCTYPE busconfig PUBLIC \"-//freedesktop//DTD D-Bus Bus Configuration 1.0//EN\"\n"
               " \"http://www.freedesktop.org/standards/dbus/1.0/busconfig.dtd\">\n"
               "<busconfig>\n"
               "  <type>session</type>\n"
               "  <keep_umask/>\n"
               "  <listen>unix:tmpdir=/tmp</listen>\n"
               "  <auth>EXTERNAL</auth>\n"
               "  <servicedir>" services "</servicedir>\n"
               "  <policy context=\"default\">\n"
               "    <allow send_destination=\"*\" eavesdrop=\"true\"/>\n"
               "    <allow eavesdrop=\"true\"/>\n"
               "    <allow own=\"*\"/>\n"
               "  </policy>\n"
               "</busconfig>\n"))
    config))

(defn store-bin
  "Resolve BIN from Guix package PKG: PATH first, then any
  /gnu/store/*-PKG-*/bin/BIN, else `guix build PKG`."
  [pkg bin]
  (or (some-> (fs/which bin) str)
      (some-> (sort (fs/glob "/gnu/store" (str "*-" pkg "-*/bin/" bin))) last str)
      (let [{:keys [exit out err]} (p/shell {:out :string :err :string :continue true} "guix" "build" pkg)]
        (when-not (zero? exit)
          (throw (ex-info (str "cannot locate " bin ": guix build " pkg " failed: " err) {:pkg pkg :bin bin})))
        (str (last (str/split-lines (str/trim out))) "/bin/" bin))))

(defn dbus-bin
  "Resolve NAME (dbus-daemon or dbus-run-session): PATH first, then any
  /gnu/store/*-dbus-*/bin/NAME, else `guix build dbus`."
  [name]
  (store-bin "dbus" name))

(defn start-portal-free-dbus!
  "Start a portal-free dbus-daemon listening at DIR/bus with a private
  XDG_RUNTIME_DIR so activated services can never touch the live /run/user/<uid>/doc.
  Returns {:proc :address :socket :config :runtime}."
  [dir & [{:keys [flatpak-portal? runtime env]}]]
  (let [rt (or runtime (let [r (str dir "/run")]
                         (fs/create-dirs r)
                         (fs/set-posix-file-permissions r "rwx------")
                         r))
        config (write-portal-free-dbus-config! dir {:flatpak-portal? flatpak-portal?})
        sock (str dir "/bus")
        addr (str "unix:path=" sock)
        bus-env (-> (into {} (or env (System/getenv)))
                    (dissoc "DBUS_SESSION_BUS_ADDRESS")
                    (assoc "XDG_RUNTIME_DIR" rt))
        proc (p/process [(dbus-bin "dbus-daemon") (str "--config-file=" config) "--nofork" (str "--address=" addr)]
                        {:env bus-env :out :discard :err :discard})]
    (when-not (eventually #(fs/exists? sock) 10000)
      (stop! proc)
      (throw (ex-info (str "portal-free dbus-daemon failed to bind " sock) {:dir dir})))
    {:proc proc :address addr :socket sock :config config :runtime rt}))
