(ns vela-ipc
  "vela's control socket for desktop scripts: one form per connection
  ($VELA_SOCKET), one line back. The window queries answer in Hyprland's JSON
  shape (vela.compat), so addresses are \"0x<id>\"."
  (:require [cheshire.core :as json]
            [clojure.string :as str])
  (:import (java.net UnixDomainSocketAddress)
           (java.nio.channels Channels SocketChannel)))

(def ^:dynamic *socket*
  "A socket to use instead, such as session/wayland-env's VELA_SOCKET for a
  process that runs outside the session."
  nil)

(defn socket
  "vela's socket: *socket*, else $VELA_SOCKET, which vela sets for what it
  starts (session/wayland-env finds it for a service), else vela ctl's
  default. Never guessed from WAYLAND_DISPLAY alone, so a test that drops
  VELA_SOCKET (checks/common.clj's hermetic-env) cannot reach your vela."
  []
  (or *socket*
      (not-empty (System/getenv "VELA_SOCKET"))
      "/tmp/vela.sock"))

(defn running?
  "Whether vela is reachable from this process."
  []
  (.exists (java.io.File. ^String (socket))))

(defn ctl
  "Send FORM (a string, or data printed with pr-str) to vela and return its
  reply, trimmed. Throws when vela is not reachable."
  [form]
  (with-open [ch (SocketChannel/open (UnixDomainSocketAddress/of ^String (socket)))]
    (let [out (Channels/newOutputStream ch)
          in (java.io.BufferedReader. (java.io.InputStreamReader. (Channels/newInputStream ch) "UTF-8"))]
      (.write out (.getBytes (str (if (string? form) form (pr-str form)) "\n") "UTF-8"))
      (.flush out)
      (.shutdownOutput ch)
      (str/trim (or (.readLine in) "")))))

(defn- query [what] (json/parse-string (ctl [:hyprctl what]) true))

(defn clients "Every window: [{:address :class :title :workspace ..}]." [] (query "clients"))
(defn active-window "The focused window, or {} when none has focus." [] (query "activewindow"))
(defn active-workspace [] (query "activeworkspace"))
(defn monitors [] (query "monitors"))

(defn id
  "vela's window id from an address \"0x2a\", a decimal string or a number."
  [w]
  (cond (integer? w) (long w)
        (string? w) (if-let [[_ hex] (re-find #"^0x([0-9a-fA-F]+)$" w)]
                      (Long/parseLong hex 16)
                      (parse-long w))
        :else nil))

(defn focus!
  "Focus window W (an address or id) when it still exists."
  [w]
  (when-let [i (id w)]
    (ctl (list 'let ['id i] '(when (some #(= id (:id %)) (vela.main/windows)) (vela.main/focus! id))))))

(defn spawn!
  "Start ARGV from vela, outside the caller's process group."
  [& argv]
  (ctl (apply list 'vela.default/spawn! argv)))

(defn notify!
  "A toast with SUMMARY and BODY."
  [summary body]
  (ctl (list 'vela.main/notify! summary body)))

;; Window actions as data, as keybindings/bindings.edn and leader.edn write
;; them: ["focus" {:direction "left"}], ["window.close"].

(def ^:private directions #{"left" "down" "up" "right"})

(defn form
  "The vela.main form for action D, or nil when vela has none."
  [[path {:keys [direction workspace window]} :as d]]
  (when (and (vector? d) (<= 1 (count d) 2))
    (case path
      "focus" (cond (directions direction) (list 'vela.main/focus-dir! (keyword direction))
                    (integer? workspace) (list 'vela.main/switch-workspace! workspace)
                    window (when-let [i (id (str/replace (str window) #"^address:" ""))]
                             (list 'vela.main/focus! i)))
      "window.move" (cond (directions direction) (list 'vela.main/move-dir! (keyword direction))
                          (integer? workspace) (list 'vela.main/move-to-workspace! workspace))
      "window.fullscreen" '(vela.main/toggle-fullscreen!)
      "window.float" '(vela.main/toggle-float!)
      "window.close" '(vela.main/close-focused!)
      nil)))

(defn action?
  "Whether D has an action's shape: [\"path\"] or [\"path\" {args}]."
  [d]
  (and (vector? d) (<= 1 (count d) 2) (string? (first d))
       (boolean (re-matches #"[a-z_]+(\.[a-z_]+)?" (first d)))
       (or (= 1 (count d)) (map? (second d)))))

(defn valid?
  "Whether vela can run action D."
  [d]
  (and (action? d) (some? (form d))))

(defn dispatch!
  "Run action D in vela. Throws when vela has no such action or refuses it."
  [d]
  (let [f (or (form d) (throw (ex-info (str "vela has no action " (pr-str d)) {:dispatcher d})))
        reply (ctl f)]
    (when (str/starts-with? reply "{:error")
      (throw (ex-info (str "vela refused " (pr-str f) ": " reply) {:dispatcher d})))
    reply))
