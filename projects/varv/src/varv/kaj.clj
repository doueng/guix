(ns varv.kaj
  "Local Unix-socket bridge to the `kaj` session multiplexer daemon.
  Kaj binds zero TCP ports; varv.web proxies authenticated Tailscale requests
  to `$XDG_RUNTIME_DIR/kaj/kaj.sock`."
  (:require [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.net UnixDomainSocketAddress]
           [java.nio ByteBuffer]
           [java.nio.channels SocketChannel]))

(defn socket-path []
  (or (not-empty (System/getenv "KAJ_SOCKET"))
      (str (or (not-empty (System/getenv "XDG_RUNTIME_DIR")) "/tmp") "/kaj/kaj.sock")))

(defn values-dir []
  (str (or (not-empty (System/getenv "XDG_STATE_HOME"))
           (str (System/getProperty "user.home") "/.local/state"))
       "/kaj/values"))

(defn- valid-pane-id? [pane-id]
  (boolean (and (or (string? pane-id) (integer? pane-id))
                (re-matches #"\d+" (str pane-id)))))

(defn- unsafe-cmd? [cmd]
  (boolean (or (not (string? cmd))
               (str/blank? cmd)
               (re-find #"[\r\n\u0000]" cmd))))

(defn send-command
  "Send a single newline-delimited control command to kaj.sock and parse JSON reply."
  ([cmd] (send-command (socket-path) cmd))
  ([path cmd]
   (if (unsafe-cmd? cmd)
     {:ok false :error "invalid command"}
     (let [f (java.io.File. ^String path)]
       (if-not (.exists f)
         {:ok false :running false :error "kaj daemon not running"}
         (try
           (with-open [ch (SocketChannel/open (UnixDomainSocketAddress/of ^String path))]
             (let [payload (.getBytes (str (str/trim cmd) "\n") "UTF-8")
                   wbuf (ByteBuffer/wrap payload)]
               (while (.hasRemaining wbuf) (.write ch wbuf))
               (let [out (java.io.ByteArrayOutputStream.)
                     rbuf (ByteBuffer/allocate 8192)]
                 (loop []
                   (.clear rbuf)
                   (let [n (.read ch rbuf)]
                     (when (pos? n)
                       (.write out (.array rbuf) 0 n)
                       (recur))))
                 (let [txt (str/trim (.toString out "UTF-8"))]
                   (if (str/blank? txt)
                     {:ok false :error "empty reply"}
                     (json/parse-string txt true))))))
           (catch Exception e
             {:ok false :running false :error (or (ex-message e) (str e))})))))))

(defn status
  ([] (status (socket-path)))
  ([path] (send-command path "status")))

(defn read-pane-table
  "If a structured skal value snapshot exists for PANE-ID, return its :table card data."
  [pane-id]
  (when (valid-pane-id? pane-id)
    (let [f (java.io.File. (str (values-dir) "/" pane-id ".edn"))]
      (when (.exists f)
        (try (:table (edn/read-string (slurp f)))
             (catch Exception _ nil))))))

(defn pane-frame
  ([pane-id] (pane-frame (socket-path) pane-id))
  ([path pane-id]
   (if-not (valid-pane-id? pane-id)
     {:ok false :error "invalid pane-id"}
     (let [res (send-command path (str "phone.frame " pane-id))]
       (if-let [tbl (and (:ok res) (read-pane-table pane-id))]
         (assoc res :table tbl)
         res)))))

(defn send-input!
  "Forward UTF-8 / VT key bytes to PANE-ID's PTY via `kaj ctl input <id> <b64>`."
  ([pane-id text] (send-input! (socket-path) pane-id text))
  ([path pane-id text]
   (cond
     (not (valid-pane-id? pane-id)) {:ok false :error "invalid pane-id"}
     (not (string? text)) {:ok false :error "invalid text"}
     (> (count text) 2048) {:ok false :error "input too large"}
     :else
     (let [b64 (.encodeToString (java.util.Base64/getEncoder) (.getBytes ^String text "UTF-8"))]
       (send-command path (str "input " pane-id " " b64))))))

(defn ctl!
  ([op] (ctl! (socket-path) op))
  ([path {:keys [op arg]}]
   (let [allowed #{"tab.new" "tab.close" "tab.next" "tab.prev" "tab.select"
                   "tab.move_left" "tab.move_right" "tab.rename" "focus" "checkpoint"}]
     (cond (not (contains? allowed op))
           {:ok false :error (str "unsupported op: " op)}
           (and (some? arg) (re-find #"[\r\n\u0000]" (str arg)))
           {:ok false :error "invalid arg"}
           :else
           (send-command path (if (some? arg) (str op " " arg) op))))))
