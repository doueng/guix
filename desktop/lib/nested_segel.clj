(ns nested-segel
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [test-env :as te]))

(def ^:private test-display-bin
  (let [local (some-> *file* fs/real-path fs/parent fs/parent (fs/path "bin" "test-display"))]
    (if (and local (fs/executable? local)) (str local) "test-display")))

(def ^:dynamic *bin* "The segel to run, when the caller has already found one." nil)

(defn bin
  []
  (or *bin*
      (not-empty (System/getenv "SEGEL_BIN"))
      (some-> (fs/which "segel") str)
      (throw (ex-info "segel not found: set SEGEL_BIN or install segel" {}))))

(defn- wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 100) (recur (+ t 100))))))

(defn start!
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
                      "if command -v dbus-run-session >/dev/null 2>&1; then\n"
                      "  exec dbus-run-session -- '" (bin) "' --headless\n"
                      "else\n"
                      "  exec '" (te/dbus-bin "dbus-run-session") "' '--dbus-daemon=" (te/dbus-bin "dbus-daemon") "' -- '" (bin) "' --headless\n"
                      "fi\n"))
    (fs/set-posix-file-permissions script "rwxr-xr-x")
    (let [proc (p/process {:out out :err out} test-display-bin "--name" display "exec" "--" script)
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
  [v & [windows?]]
  (cond-> {"SEGEL_SOCKET" (:socket v)}
    windows? (assoc "WAYLAND_DISPLAY" (:wayland v))))

(defn ctl
  [v form]
  (let [{:keys [out]} (p/sh {:extra-env {"SEGEL_SOCKET" (:socket v)}} (bin) "ctl" (pr-str form))
        s (str/trim (str out))]
    (try (edn/read-string s) (catch Exception _ s))))

(defn launcher
  [v & [n]]
  (ctl v (list 'let ['l '(:launcher @segel.main/ui-state)]
               (list 'when 'l {:prompt '(:prompt l) :query '(:query l)
                               :rows (list 'mapv '(juxt :label :keys :source) (list 'take (or n 5) '(:matches l)))}))))

(defn hints
  [v]
  (ctl v '(some->> (:winhints @segel.main/ui-state) :targets (mapv #(select-keys % [:label :x :y :w :h])))))

(defn type!
  [v text]
  (doseq [c text]
    (ctl v (list 'let ['k {:char (str c) :pressed? true}]
                 '(cond (:launcher @segel.main/ui-state) (#'segel.main/handle-launcher-key! k)
                        (:winhints @segel.main/ui-state) (#'segel.main/handle-winhints-key! k))))))

(defn key!
  [v key]
  (ctl v (list '#'segel.main/handle-launcher-key! {:key key :pressed? true})))
