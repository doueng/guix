(ns brygga.nested-segel
  "A segel of its own for an end-to-end test: segel --nested as a window in a
  test-display, on a private D-Bus session, its control socket, config and
  state under the test's ROOT, so it never takes the person's segel socket,
  notifications or clipboard history. It draws the launcher (Cmd+Space, Rex's
  M-x) and tiny fingers' labels; ctl reads and drives them as segel's own
  keys would."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(defn bin
  "SEGEL_BIN, else the segel on PATH."
  []
  (or (not-empty (System/getenv "SEGEL_BIN"))
      (some-> (fs/which "segel") str)
      (throw (ex-info "segel not found: set SEGEL_BIN or install segel" {}))))

(defn- wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 100) (recur (+ t 100))))))

(defn start!
  "Start segel --nested in test-display DISPLAY with CONFIG-DIR (a directory
  holding init.clj, or nil for segel's defaults). Returns {:proc :socket
  :wayland :root}, :wayland the nested display's socket name in the test
  display's XDG_RUNTIME_DIR. ENV, a map, is exported to segel and so to what
  its keys start, such as REX_SERVER and HOME, keeping them off the person's."
  [root display & [config-dir env]]
  (let [dir (str root "/segel")
        cfg (str dir "/config")
        socket (str dir "/segel.sock")
        out (str dir "/segel.out")
        script (str dir "/start.sh")]
    (fs/create-dirs (str cfg "/segel"))
    (when config-dir
      (doseq [f (fs/list-dir config-dir)]
        (fs/copy f (str cfg "/segel/" (fs/file-name f)) {:replace-existing true})))
    (spit script (str "#!/bin/sh\n"
                      (apply str (for [[k v] env] (str "export " k "='" v "'\n")))
                      "export XDG_CONFIG_HOME='" cfg "' XDG_STATE_HOME='" dir "/state'"
                      " SEGEL_LISTEN_SOCKET='" socket "' RODER_SOCKET='" dir "/roder.sock'\n"
                      "exec dbus-run-session -- '" (bin) "' --nested\n"))
    (fs/set-posix-file-permissions script "rwxr-xr-x")
    (let [proc (p/process {:out out :err out} "test-display" "--name" display "exec" "--" script)
          wayland (wait-for 20000 #(some->> (slurp out) (re-find #"WAYLAND_DISPLAY=(\S+)") second))]
      (when-not (and wayland (wait-for 10000 #(fs/exists? socket)))
        (p/destroy-tree proc)
        (throw (ex-info (str "nested segel did not start: " (when (fs/exists? out) (slurp out))) {})))
      {:proc proc :socket socket :wayland wayland :root dir})))

(defn stop! [{:keys [proc]}]
  (when proc
    (p/destroy-tree proc)
    (deref proc 3000 nil)))

(defn env
  "What a client of the nested segel needs: its socket. WAYLAND_DISPLAY too
  when WINDOWS? is true, so the client's windows open in it."
  [v & [windows?]]
  (cond-> {"SEGEL_SOCKET" (:socket v)}
    windows? (assoc "WAYLAND_DISPLAY" (:wayland v))))

(defn ctl
  "Evaluate FORM (data) in the nested segel, as segel ctl does; its reply read
  as EDN, or the raw text when it is not EDN."
  [v form]
  (let [{:keys [out]} (p/sh {:extra-env {"SEGEL_SOCKET" (:socket v)}} (bin) "ctl" (pr-str form))
        s (str/trim (str out))]
    (try (edn/read-string s) (catch Exception _ s))))

(defn launcher
  "The open launcher as {:prompt :query :rows [[label keys source] ..]}, its
  first N rows, or nil when it is closed."
  [v & [n]]
  (ctl v (list 'let ['l '(:launcher @segel.main/ui-state)]
               (list 'when 'l {:prompt '(:prompt l) :query '(:query l)
                               :rows (list 'mapv '(juxt :label :keys :source) (list 'take (or n 5) '(:matches l)))}))))

(defn hints
  "The tiny fingers segel shows, [{:label :x :y :w :h}], or nil."
  [v]
  (ctl v '(some->> (:winhints @segel.main/ui-state) :targets (mapv #(select-keys % [:label :x :y :w :h])))))

(defn type!
  "Type TEXT into the open launcher or hints, a key per character, as segel's
  keyboard grab delivers them."
  [v text]
  (doseq [c text]
    (ctl v (list 'let ['k {:char (str c) :pressed? true}]
                 '(cond (:launcher @segel.main/ui-state) (#'segel.main/handle-launcher-key! k)
                        (:winhints @segel.main/ui-state) (#'segel.main/handle-winhints-key! k))))))

(defn key!
  "Press KEY (\"enter\", \"escape\", \"down\") in the open launcher."
  [v key]
  (ctl v (list '#'segel.main/handle-launcher-key! {:key key :pressed? true})))
