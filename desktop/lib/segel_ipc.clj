(ns segel-ipc
  (:require [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import (java.net UnixDomainSocketAddress)
           (java.nio.channels Channels SocketChannel)))

(def ^:dynamic *socket* nil)

(defn- runtime-socket []
  (when-let [rt (not-empty (System/getenv "XDG_RUNTIME_DIR"))]
    (let [disp-file (java.io.File. (str rt "/segel-session.display"))
          from-file (when (.exists disp-file)
                      (try (not-empty (str/trim (slurp disp-file))) (catch Exception _ nil)))
          candidates (keep identity
                           [(when from-file (str rt "/segel-" from-file ".sock"))
                            (when-let [wl (not-empty (System/getenv "WAYLAND_DISPLAY"))]
                              (str rt "/segel-" wl ".sock"))])]
      (first (filter #(.exists (java.io.File. ^String %)) candidates)))))

(defn socket []
  (or *socket*
      (not-empty (System/getenv "SEGEL_SOCKET"))
      (runtime-socket)
      "/tmp/segel.sock"))

(defn running? []
  (.exists (java.io.File. ^String (socket))))

(defn ctl [form]
  (with-open [ch (SocketChannel/open (UnixDomainSocketAddress/of ^String (socket)))]
    (let [out (Channels/newOutputStream ch)
          in (java.io.BufferedReader. (java.io.InputStreamReader. (Channels/newInputStream ch) "UTF-8"))]
      (.write out (.getBytes (str (if (string? form) form (pr-str form)) "\n") "UTF-8"))
      (.flush out)
      (.shutdownOutput ch)
      (str/trim (or (.readLine in) "")))))

(defn- query [what] (json/parse-string (ctl [:hyprctl what]) true))

(defn clients [] (query "clients"))
(defn active-window [] (query "activewindow"))
(defn active-workspace [] (query "activeworkspace"))
(defn monitors [] (query "monitors"))

(defn id [w]
  (cond (integer? w) (long w)
        (string? w) (if-let [[_ hex] (re-find #"^0x([0-9a-fA-F]+)$" w)]
                      (Long/parseLong hex 16)
                      (parse-long w))
        :else nil))

(defn focus! [w]
  (when-let [i (id w)]
    (ctl (list 'let ['id i] '(when (some #(= id (:id %)) (segel.main/windows)) (segel.main/focus! id))))))

(defn spawn! [& argv]
  (ctl (apply list 'segel.default/spawn! argv)))

(defn notify! [summary body & kvs]
  (ctl (apply list 'segel.main/notify! summary body kvs)))

(defn capture!
  "Ask segel to capture the framebuffer (or a logical :region map) directly to PATH.
  Returns {:path :width :height} or nil."
  ([path] (capture! path nil))
  ([path opts]
   (let [reply (ctl (if opts
                      (list 'segel.core/capture! path opts)
                      (list 'segel.core/capture! path)))
         v (try (edn/read-string reply) (catch Exception _ nil))]
     (when (and (map? v) (:path v)) v))))

(defn region-picker!
  "Open segel's native interactive region picker and block until the user picks
  a region (returns {:x :y :w :h}) or cancels with Escape/right-click (returns nil)."
  ([] (region-picker! nil))
  ([boxes]
   (let [req (cond-> {:op :region-picker} (some? boxes) (assoc :boxes (vec boxes)))
         reply (ctl [:request req])
         v (try (edn/read-string reply) (catch Exception _ nil))]
     (when (and (map? v) (:ok v) (map? (:value v)))
       (:value v)))))

(def ^:private directions #{"left" "down" "up" "right"})

(defn form [[path {:keys [direction workspace window]} :as d]]
  (when (and (vector? d) (<= 1 (count d) 2))
    (case path
      "focus" (cond (directions direction) (list 'segel.main/focus-dir! (keyword direction))
                    (integer? workspace) (list 'segel.main/switch-workspace! workspace)
                    window (when-let [i (id (str/replace (str window) #"^address:" ""))]
                             (list 'segel.main/focus! i)))
      "window.move" (cond (directions direction) (list 'segel.main/move-dir! (keyword direction))
                          (integer? workspace) (list 'segel.main/move-to-workspace! workspace))
      "window.fullscreen" '(segel.main/toggle-fullscreen!)
      "window.float" '(segel.main/toggle-float!)
      "window.close" '(segel.main/close-focused!)
      nil)))

(defn action? [d]
  (and (vector? d) (<= 1 (count d) 2) (string? (first d))
       (boolean (re-matches #"[a-z_]+(\.[a-z_]+)?" (first d)))
       (or (= 1 (count d)) (map? (second d)))))

(defn valid? [d]
  (and (action? d) (some? (form d))))

(defn dispatch! [d]
  (let [f (or (form d) (throw (ex-info (str "segel has no action " (pr-str d)) {:dispatcher d})))
        reply (ctl f)]
    (when (str/starts-with? reply "{:error")
      (throw (ex-info (str "segel refused " (pr-str f) ": " reply) {:dispatcher d})))
    reply))
