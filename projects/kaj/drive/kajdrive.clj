;; kajdrive: run a program in a pane of its own throwaway Kaj daemon (never
;; yours) and drive it with steps that are data, waiting on states, never on
;; fixed sleeps. The successor of guix's rexdrive for skal's and Tern's
;; terminal-level tests: each scenario gets its own headless daemon
;; (WAYLAND_DISPLAY empty, its own KAJ_SOCKET, XDG_RUNTIME_DIR and HOME), its
;; pane resized to the scenario's :size with `kaj ctl pane.resize` before the
;; program starts, and keys sent as the bytes a terminal sends. The program
;; gets no KAJ_NATIVE_FD, so it draws through the terminal (as in any other
;; terminal), which Kaj's emulator turns into the screen `kaj ctl read` shows.
;;
;; A scenario: {:name :cmd [argv] :cwd :size [cols rows] :env {} :steps [...]}.
;; Steps:
;;   [:type "text"]            the text's bytes
;;   [:key "ctrl+c"]           one key (enter, backspace, escape, tab, alt+space, ctrl+<c>, alt+<c>)
;;   [:keys ["a" "b"]]         several keys
;;   [:screen "text"]          wait until the screen (and 200 lines of scrollback) contains text
;;   [:visible "text"]         wait until the visible screen contains text
;;   [:fg "name"]              wait until the pane's foreground process is name
;;   [:file path "text"]       wait until the file holds exactly text
;;   [:expect name]            wait until the screen and cursor are exactly
;;                             <:golden>/<scenario>.<name>.txt, then check they hold 30 ms
;; KAJDRIVE_UPDATE=1 makes :expect write what it sees as the golden instead.
;; KAJ_BIN picks the kaj binary (else this checkout's zig-out/bin/kaj, else kaj on PATH).
(ns kajdrive
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def timeout-ms 15000)

(declare stop! clip-log)

(def ^:private built
  (str (fs/path (fs/parent (fs/parent (fs/absolutize *file*))) "zig-out" "bin" "kaj")))

(defn kaj-bin
  "KAJ_BIN, else the kaj built beside this file (zig build), else kaj on PATH."
  []
  (or (System/getenv "KAJ_BIN") (when (fs/executable? built) built) (some-> (fs/which "kaj") str)))

(defn- b64 [^String s]
  (.encodeToString (java.util.Base64/getEncoder) (.getBytes s "UTF-8")))

(defn ctl [{:keys [env]} & args]
  (let [r (apply p/shell {:out :string :err :string :continue true :env env} (kaj-bin) "ctl" (map str args))]
    (when (zero? (:exit r)) (:out r))))

(defn ctl-json [k & args]
  (some-> (apply ctl k args) (json/parse-string true)))

(defn- poll [ms f]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (let [v (try (f) (catch Exception _ nil))]
        (cond v v
              (< (System/currentTimeMillis) deadline) (do (Thread/sleep 20) (recur))
              :else nil)))))

(defn- base-env [extra rt]
  (-> (into {} (System/getenv))
      (dissoc "WAYLAND_DISPLAY" "SEGEL_SOCKET" "SGTG2_SOCKET" "KAJ_PANE" "KAJ_NATIVE_FD"
              "OSC7577_TOKEN" "KAJ_PROFILE" "DBUS_SESSION_BUS_ADDRESS")
      (merge {"XDG_RUNTIME_DIR" (str rt "/run") "HOME" (str rt "/home")
              "XDG_CONFIG_HOME" (str rt "/config") "XDG_STATE_HOME" (str rt "/state")
              "WAYLAND_DISPLAY" "" "SGTG2_SOCKET" "" "SEGEL_SOCKET" (str rt "/no-segel")
              "DBUS_SESSION_BUS_ADDRESS" (str "unix:path=" rt "/no-bus")}
             extra
             {"KAJ_SOCKET" (str rt "/kaj.sock")})))

(defn start!
  "A headless Kaj whose one pane runs argv in cwd at cols x rows. Returns a
  handle for the other functions; stop! it."
  [{:keys [cmd cwd size env]}]
  (let [rt (str (fs/create-temp-dir {:prefix "kajdrive-"}))
        _ (doseq [d ["run" "home" "config" "state"]] (fs/create-dirs (str rt "/" d)))
        go (str rt "/go")
        launcher (str rt "/launch.sh")
        env (base-env env rt)]
    ;; The pane's shell waits for go, so the program starts at its size.
    (spit launcher (str "#!/bin/sh\nwhile [ ! -e " go " ]; do sleep 0.01; done\ncd "
                        (pr-str (str cwd)) " || exit 1\nunset KAJ_NATIVE_FD\nexec"
                        (apply str (map #(str " '" (str/replace (str %) "'" "'\\''") "'") cmd)) "\n"))
    (fs/set-posix-file-permissions launcher "rwx------")
    (let [env (assoc env "KAJ_SHELL" launcher "SHELL" "/bin/sh")
          proc (p/process {:env env :out (str rt "/kaj.log") :err (str rt "/kaj.log")} (kaj-bin) "server")
          k {:rt rt :env env :proc proc :size size}
          pane (poll timeout-ms #(:id (first (:tabs (ctl-json k "status")))))]
      (when-not pane
        (stop! k)
        (throw (ex-info "kaj did not start" {:log (slurp (str rt "/kaj.log"))})))
      (let [[c r] size
            resized (ctl-json k "pane.resize" pane c r)]
        (when-not (:ok resized)
          (stop! k)
          (throw (ex-info (str "this kaj has no pane.resize: build kaj from its checkout or set KAJ_BIN (" (kaj-bin) ")") {}))))
      (spit go "")
      (assoc k :pane pane))))

(defn stop! [{:keys [proc rt]}]
  (when proc
    (p/destroy-tree proc)
    (poll 5000 #(not (.isAlive ^Process (:proc proc)))))
  (fs/delete-tree rt))

(defn send! [k s] (ctl k "input" (:pane k) (b64 s)))

(defn key-bytes [name]
  (let [[_ mod c] (re-matches #"(?:(ctrl|alt)\+)?(.+)" name)
        base (case c "enter" "\r" "backspace" "\u007f" "escape" "\u001b" "tab" "\t" "space" " " c)]
    (case mod
      "ctrl" (str (char (bit-and (int (first base)) 0x1f)))
      "alt" (str "\u001b" base)
      base)))

(defn screen
  "The pane's visible screen: rows lines, trailing spaces trimmed."
  [k]
  (let [[_ rows] (:size k)
        lines (str/split-lines (or (ctl k "read" (:pane k)) ""))]
    (vec (take rows (concat (map str/trimr lines) (repeat ""))))))

(defn snapshot
  "The screen and the cursor (1-based), as goldens hold them."
  [k]
  (let [c (ctl-json k "cursor" (:pane k))]
    (str (str/join "\n" (screen k)) "\n-- cursor " (inc (:row c)) "," (inc (:col c)) "\n")))

(defn- children [pid]
  (->> (fs/glob "/proc" "[0-9]*")
       (keep #(try (let [st (slurp (str % "/stat"))
                         fields (str/split (subs st (inc (str/last-index-of st ")"))) #" ")]
                     (when (= (str pid) (nth fields 2)) (parse-long (str (fs/file-name %)))))
                   (catch Exception _ nil)))))

(defn foreground
  "The comm of the pane's foreground process group leader."
  [k]
  (let [root (first (children (.pid ^Process (:proc (:proc k)))))
        st (slurp (str "/proc/" root "/stat"))
        fields (str/split (subs st (inc (str/last-index-of st ")"))) #" ")
        tpgid (nth fields 6)]
    (str/trim (slurp (str "/proc/" tpgid "/comm")))))

(defn- fail [what got] {:fail what :got got})

(defn step! [k golden-dir name [op a b]]
  (case op
    :type (do (send! k a) nil)
    :key (do (send! k (key-bytes a)) nil)
    :keys (do (send! k (apply str (map key-bytes a))) nil)
    :screen (when-not (poll timeout-ms #(str/includes? (or (ctl k "read" (:pane k) 200) "") a))
              (fail (str "screen has " (pr-str a)) (str/join "\n" (screen k))))
    :visible (when-not (poll timeout-ms #(str/includes? (str/join "\n" (screen k)) a))
               (fail (str "visible " (pr-str a)) (str/join "\n" (screen k))))
    :fg (when-not (poll timeout-ms #(= a (foreground k)))
          (fail (str "foreground " a) (try (foreground k) (catch Exception e (ex-message e)))))
    :file (when-not (poll timeout-ms #(= b (slurp a)))
            (fail (str a " holds " (pr-str b)) (try (slurp a) (catch Exception _ nil))))
    :expect (let [file (str golden-dir "/" name "." a ".txt")]
              (if (System/getenv "KAJDRIVE_UPDATE")
                (do (poll 2000 (constantly false)) (spit file (snapshot k)) nil)
                (let [want (slurp file)
                      held (poll timeout-ms #(and (= want (snapshot k))
                                                  (do (Thread/sleep 30) (= want (snapshot k)))))]
                  (when-not held (fail (str "golden " file "\nwant:\n" want) (snapshot k))))))))

(defn run!
  "Runs one scenario; {:name :ok true} or {:name :failed step :fail :got}."
  [{:keys [name steps golden] :as sc}]
  (let [k (start! sc)]
    (try
      (loop [[s & more] steps i 0]
        (if-not s
          {:name name :ok true}
          (if-let [f (step! k golden name s)]
            (assoc f :name name :step i :at s :log (clip-log k))
            (recur more (inc i)))))
      (catch Exception e {:name name :fail (ex-message e) :step -1})
      (finally (stop! k)))))

(defn clip-log [k]
  (let [s (try (slurp (str (:rt k) "/kaj.log")) (catch Exception _ ""))]
    (subs s (max 0 (- (count s) 800)))))

(defn run-all!
  "Runs scenarios at once, each in its own daemon."
  [scenarios]
  (mapv deref (mapv #(future (run! %)) scenarios)))

(defn report
  "Prints a result; true when it passed."
  [{:keys [name ok fail got step at log]}]
  (if ok
    (println "ok  " name)
    (do (println "FAIL" name "step" step (pr-str at) "-" fail)
        (println "got:") (println got)
        (when (seq log) (println "kaj log:") (println log))))
  (boolean ok))
