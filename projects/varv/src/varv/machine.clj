(ns varv.machine
  "The laptop varv runs on, as the phone sees it: which boot it
  is in, whether anyone is logged in at its screen, and a reboot or a login the
  phone can ask for. Both are root's to do, so varv only runs `biogate exec`:
  biogate waits for the person's Face ID or Touch ID and then hands the
  approval to ~/guix's root helper, which acts and logs each in its system log.
  On a host without biogate a reboot is still the request file the root helper
  acts on. varv answering in a new boot means the laptop is back."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(defn- own-uid []
  (or (some->> (slurp "/proc/self/status") (re-find #"(?m)^Uid:\s+(\d+)") second) "0"))

(def ^:dynamic *paths*
  "Where the machine says these things; tests point them at a fixture. A key
  left out counts as absent, so a fixture never reaches the live biogate."
  {:boot-id "/proc/sys/kernel/random/boot_id"
   :stat "/proc/stat"
   :requests "/run/root-helper/requests"
   :socket "/run/root-helper/socket"
   :log "/var/log/root-helper/system.log"
   :biogate-pubkey "/run/biogate/pubkey"
   :biogate-bin "/run/current-system/profile/bin/biogate"
   :biogate-command "biogate"
   :biogate-health-url (str (or (not-empty (System/getenv "VARV_BIOGATE_URL")) "http://127.0.0.1:8767") "/health")
   :elogind-user (str "/run/systemd/users/" (own-uid))
   :elogind-sessions "/run/systemd/sessions"})

(def ^:dynamic *settle-ms*
  "How long a request waits for biogate to refuse at once, so that the reply
  itself can carry the refusal."
  400)

(def ^:dynamic *health-timeout-ms*
  "How long GET /health to biogate waits before treating it as unavailable."
  500)

(def approval-ms
  "When to give up on a `biogate exec`: past the 60 s it waits for approval and
  the root helper's own work, so only a hung one is killed."
  90000)

(defonce ^{:doc "The last op asked for, or nil: {:kind :status :error :at}."} pending-op (atom nil))

(defn- there? [f] (boolean (and f (fs/exists? f))))

(defn- read-file
  "F's text, or nil: elogind may remove a session's file at any moment."
  [f]
  (try (when (and f (fs/readable? f)) (slurp f))
       (catch Exception _ nil)))

(defn- last-log-line [prefix]
  (some->> (read-file (:log *paths*)) str/split-lines (filter #(str/includes? % prefix)) last))

(defn- fields
  "An elogind state file's KEY=VALUE lines as a map, or nil without the file."
  [f]
  (some->> (read-file f) (re-seq #"(?m)^([A-Z_]+)=(.*)$") (into {} (map (fn [[_ k v]] [k v])))))

(defn- desktop?
  "Whether an elogind session is someone at the laptop's screen. sshd opens
  active user sessions too, which must not hide the login screen."
  [{:strs [CLASS STATE TYPE REMOTE]}]
  (and (= "user" CLASS)
       (not= "1" REMOTE)
       (or (= "active" STATE) (= "wayland" TYPE))))

(defn- session []
  (let [{:keys [elogind-user elogind-sessions]} *paths*
        sid (not-empty (get (fields elogind-user) "DISPLAY"))]
    (cond (and sid elogind-sessions (desktop? (fields (str (fs/path elogind-sessions sid)))))
          {:session-state "logged-in" :session-display sid}
          (there? elogind-user) {:session-state "login-screen"}
          :else {:session-state "unknown"})))

(defn http!
  "METHOD to the loopback URL with no body: {:status :body}. Throws when nothing
  answers within TIMEOUT ms."
  [method url timeout]
  (let [[_ host port path] (re-matches #"https?://([^:/]+)(?::(\d+))?(/.*)?" (str url))
        host (or host "127.0.0.1")
        port (or (some-> port parse-long) 80)]
    (with-open [sock (doto (java.net.Socket. ^String host (int port))
                       (.setSoTimeout (int timeout)))]
      (let [out (.getOutputStream sock)]
        (.write out (.getBytes (str method " " (or path "/") " HTTP/1.1\r\n"
                                    "Host: " host ":" port "\r\n"
                                    "Connection: close\r\n"
                                    "Content-Length: 0\r\n\r\n") "UTF-8"))
        (.flush out)
        (let [[head body] (str/split (slurp (.getInputStream sock)) #"\r\n\r\n" 2)
              status (some-> head (str/split #"\r\n" 2) first (str/split #"\s+") second parse-long)]
          {:status (or status 502) :body (or body "")})))))

(defn- passkey-enrolled []
  (when-let [url (:biogate-health-url *paths*)]
    (try (let [{:keys [status body]} (http! "GET" url *health-timeout-ms*)]
           (when (= 200 status) (:passkey_enrolled (json/parse-string body true))))
         (catch Exception _ nil))))

(defn- helper
  "What an op needs, {:socket :bin}, or nil when either is missing."
  []
  (let [{:keys [socket biogate-bin biogate-command]} *paths*
        bin (if (and (there? biogate-bin) (fs/executable? biogate-bin))
              biogate-bin
              (some-> biogate-command fs/which str))]
    (when (and bin (there? socket)) {:socket socket :bin bin})))

(defn- biogate-active? [] (there? (:biogate-pubkey *paths*)))

(defn state
  "The machine as GET /api/machine says it: :boot-id, :booted-at (epoch
  seconds), :session-state (logged-in, login-screen or unknown), what can be
  asked for, the root helper's last word on each, and :pending-op."
  []
  (let [biogate? (biogate-active?)
        ready? (and biogate? (some? (helper)))
        {:keys [session-state] :as session} (session)]
    (merge session
           {:boot-id (some-> (read-file (:boot-id *paths*)) str/trim)
            :booted-at (some->> (read-file (:stat *paths*)) (re-find #"(?m)^btime (\d+)") second parse-long)
            :biogate-active biogate?
            :passkey-enrolled (when biogate? (passkey-enrolled))
            :can-reboot (if biogate? ready? (boolean (some-> (:requests *paths*) fs/writable?)))
            :can-login (and ready? (= "login-screen" session-state))
            :reboot-log (last-log-line "root-helper: reboot")
            :login-log (last-log-line "root-helper: login")
            :pending-op @pending-op})))

(defn- run-biogate
  "Run `biogate exec` for KIND to its end: how the op came out."
  [{:keys [bin socket]} kind]
  (try
    (let [proc (p/process {:cmd [bin "exec" "--action" (str "root_" kind) "--target" socket "--args" kind]
                           :in "" :out :string :err :string})
          {:keys [exit out err] :as ended} (deref proc approval-ms ::timeout)]
      (cond (= ::timeout ended)
            (do (p/destroy-tree proc)
                {:status "failed" :error (str "biogate did not finish within " (quot approval-ms 1000) " s")})
            (zero? exit) {:status "ok"}
            :else {:status "failed"
                   :error (or (not-empty (str/trim (str (str/trim (str out)) "\n" (str/trim (str err)))))
                              (str "biogate exited with " exit))}))
    (catch Exception e {:status "failed" :error (or (ex-message e) (str (class e)))})))

(defn- awaiting? [op] (= "awaiting-approval" (:status op)))

(defn- start-op! [kind]
  (let [with (or (helper)
                 (throw (ex-info "No root helper or no biogate on this machine" {:error :no-helper})))
        op {:kind kind :status "awaiting-approval" :error nil :at (System/currentTimeMillis)}
        [before] (swap-vals! pending-op #(if (awaiting? %) % op))]
    (when (awaiting? before)
      (throw (ex-info (str "A " (:kind before) " is already waiting for approval") {:error :busy})))
    (deref (future (let [end (run-biogate with kind)]
                     (swap! pending-op #(if (= op %) (merge % end) %))))
           *settle-ms* nil)
    (state)))

(defn request-login!
  "Ask biogate for a desktop login from the login screen. Returns (state) once
  the op is under way, or throws with :error :already-logged-in, :busy or
  :no-helper."
  []
  (when (= "logged-in" (:session-state (session)))
    (throw (ex-info "Already logged in" {:error :already-logged-in})))
  (when-not (biogate-active?)
    (throw (ex-info "No biogate on this machine" {:error :no-helper})))
  (start-op! "login"))

(defn request-reboot!
  "Ask for a reboot, through biogate when it runs here and otherwise straight
  from the root helper. Returns (state) or throws, with :error :busy, or
  :no-helper when there is no root helper to ask."
  []
  (if (biogate-active?)
    (start-op! "reboot")
    (let [dir (:requests *paths*)]
      (when-not (and dir (fs/writable? dir))
        (throw (ex-info (str "No root helper here: " dir " is not writable") {:error :no-helper})))
      (spit (str (fs/path dir "reboot")) "")
      (state))))
