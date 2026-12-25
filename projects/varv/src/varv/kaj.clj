(ns varv.kaj
  "Local Unix-socket bridge to the `kaj` session multiplexer daemon.
  Kaj binds zero TCP ports; varv.web proxies authenticated Tailscale requests
  to `$XDG_RUNTIME_DIR/kaj/kaj.sock`."
  (:require [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.io ByteArrayOutputStream]
           [java.net UnixDomainSocketAddress]
           [java.nio ByteBuffer ByteOrder]
           [java.nio.channels SocketChannel]
           [java.util Base64]))

(def phone-flag-keyframe 1)
(def phone-flag-cursor-vis 2)
(def phone-flag-deflate 4)
(def phone-flag-has-structured-val 8)
(def phone-flag-alt-screen 16)
(def phone-flag-predict-echo-ok 32)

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

(defn- send-raw
  "Send one control command to kaj.sock: {:bytes reply} or an error map."
  [path cmd]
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
                {:bytes (.toByteArray out)})))
          (catch Exception e
            {:ok false :running false :error (or (ex-message e) (str e))}))))))

(defn send-command
  "Send a single newline-delimited control command to kaj.sock and parse JSON reply."
  ([cmd] (send-command (socket-path) cmd))
  ([path cmd]
   (let [r (send-raw path cmd)]
     (if-not (:bytes r)
       r
       (let [txt (str/trim (String. ^bytes (:bytes r) "UTF-8"))]
         (if (str/blank? txt)
           {:ok false :error "empty reply"}
           (json/parse-string txt true)))))))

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

(defn decode-b64
  "Decode a standard base64 string into raw bytes, or nil on invalid input."
  ^bytes [b64]
  (when (and (string? b64) (not (str/blank? b64)))
    (try (.decode (Base64/getDecoder) ^String b64)
         (catch IllegalArgumentException _ nil))))

(def ^:const phone-header-len 22)

(defn parse-delta-header
  "Parse Kaj's 22-byte little-endian PhoneDeltaHeader from raw BYTES, or nil if truncated."
  [^bytes b]
  (when (and (bytes? b) (>= (alength b) phone-header-len))
    (let [bb (.order (ByteBuffer/wrap b 0 phone-header-len) ByteOrder/LITTLE_ENDIAN)
          pane-id (bit-and 0xFFFF (.getShort bb 0))
          gen (.getLong bb 2)
          cols (bit-and 0xFFFF (.getShort bb 10))
          rows (bit-and 0xFFFF (.getShort bb 12))
          cursor-x (int (.getShort bb 14))
          cursor-y (int (.getShort bb 16))
          flags (bit-and 0xFF (.get bb 18))
          app-kind (bit-and 0xFF (.get bb 19))
          changed-rows (bit-and 0xFFFF (.getShort bb 20))]
      {:pane-id pane-id
       :gen gen
       :cols cols
       :rows rows
       :cursor-x cursor-x
       :cursor-y cursor-y
       :flags flags
       :app-kind app-kind
       :changed-rows changed-rows
       :keyframe? (not (zero? (bit-and flags phone-flag-keyframe)))
       :cursor-vis? (not (zero? (bit-and flags phone-flag-cursor-vis)))
       :deflate? (not (zero? (bit-and flags phone-flag-deflate)))
       :has-structured-val? (not (zero? (bit-and flags phone-flag-has-structured-val)))
       :alt-screen? (not (zero? (bit-and flags phone-flag-alt-screen)))
       :predict-echo-ok? (not (zero? (bit-and flags phone-flag-predict-echo-ok)))})))

(defn decode-delta-frame
  "Decode a full binary PhoneDeltaHeader + RLE RowDelta frame from BYTES."
  [^bytes b]
  (when-let [hdr (parse-delta-header b)]
    (let [n (alength b)
          bb (.order (ByteBuffer/wrap b) ByteOrder/LITTLE_ENDIAN)
          changed (:changed-rows hdr)]
      (loop [i 0 pos phone-header-len rows-map {}]
        (if (or (>= i changed) (> (+ pos 4) n))
          (assoc hdr :rows-map rows-map)
          (let [row-idx (bit-and 0xFFFF (.getShort bb pos))
                run-count (bit-and 0xFFFF (.getShort bb (+ pos 2)))
                [next-pos runs]
                (loop [r 0 p (+ pos 4) acc []]
                  (if (or (>= r run-count) (> (+ p 12) n))
                    [p acc]
                    (let [fg (bit-and 0xFFFFFFFF (.getInt bb p))
                          bg (bit-and 0xFFFFFFFF (.getInt bb (+ p 4)))
                          attrs (bit-and 0xFFFF (.getShort bb (+ p 8)))
                          tlen (bit-and 0xFFFF (.getShort bb (+ p 10)))
                          end (+ p 12 tlen)
                          txt (if (<= end n)
                                (String. b (int (+ p 12)) (int tlen) "UTF-8")
                                "")]
                      (recur (inc r) end (conj acc {:fg fg :bg bg :attrs attrs :text txt})))))]
            (recur (inc i) next-pos (assoc rows-map row-idx runs))))))))

(defn encode-delta-frame
  "Encode a PhoneDeltaHeader + RLE RowDelta rows into Kaj's Section 5.2 binary wire format.
  ROWS-MAP maps row-idx -> seq of {:fg :bg :attrs :text}."
  ^bytes [{:keys [pane-id gen cols rows cursor-x cursor-y flags keyframe? cursor-vis? has-structured-val?
                  alt-screen? predict-echo-ok? app-kind rows-map]
           :or {pane-id 1 gen 1 cols 80 rows 24 cursor-x 0 cursor-y 0 app-kind 0 rows-map {}}}]
  (let [flags (or flags
                  (bit-or (if keyframe? phone-flag-keyframe 0)
                          (if cursor-vis? phone-flag-cursor-vis 0)
                          (if has-structured-val? phone-flag-has-structured-val 0)
                          (if alt-screen? phone-flag-alt-screen 0)
                          (if predict-echo-ok? phone-flag-predict-echo-ok 0)))
        ordered (take 512 (sort-by key rows-map))
        out (ByteArrayOutputStream.)
        hdr-buf (.order (ByteBuffer/allocate phone-header-len) ByteOrder/LITTLE_ENDIAN)]
    (.putShort hdr-buf 0 (unchecked-short pane-id))
    (.putLong hdr-buf 2 (long gen))
    (.putShort hdr-buf 10 (unchecked-short cols))
    (.putShort hdr-buf 12 (unchecked-short rows))
    (.putShort hdr-buf 14 (unchecked-short cursor-x))
    (.putShort hdr-buf 16 (unchecked-short cursor-y))
    (.put hdr-buf 18 (unchecked-byte flags))
    (.put hdr-buf 19 (unchecked-byte app-kind))
    (.putShort hdr-buf 20 (unchecked-short (count ordered)))
    (.write out (.array hdr-buf))
    (doseq [[row-idx runs] ordered]
      (let [rh (.order (ByteBuffer/allocate 4) ByteOrder/LITTLE_ENDIAN)]
        (.putShort rh 0 (unchecked-short row-idx))
        (.putShort rh 2 (unchecked-short (count runs)))
        (.write out (.array rh)))
      (doseq [{:keys [fg bg attrs text] :or {fg 0xFFF4D6CD bg 0xFF2E1E1E attrs 0 text ""}} runs]
        (let [tb (.getBytes (str text) "UTF-8")
              run-h (.order (ByteBuffer/allocate 12) ByteOrder/LITTLE_ENDIAN)]
          (.putInt run-h 0 (unchecked-int fg))
          (.putInt run-h 4 (unchecked-int bg))
          (.putShort run-h 8 (unchecked-short attrs))
          (.putShort run-h 10 (unchecked-short (alength tb)))
          (.write out (.array run-h))
          (.write out tb))))
    (.toByteArray out)))

(defn pane-frame
  ([pane-id] (pane-frame (socket-path) pane-id))
  ([path pane-id]
   (if-not (valid-pane-id? pane-id)
     {:ok false :error "invalid pane-id"}
     (let [res (send-command path (str "phone.frame " pane-id))]
       (if-let [tbl (and (:ok res) (read-pane-table pane-id))]
         (assoc res :table tbl)
         res)))))

(defn pane-frame-bytes
  "Fetch PANE-ID's latest binary delta frame as raw byte[], parsed header, and optional table."
  ([pane-id] (pane-frame-bytes (socket-path) pane-id))
  ([path pane-id]
   (let [res (pane-frame path pane-id)]
     (if-not (:ok res)
       res
       (let [raw (cond (bytes? (:bytes res)) (:bytes res)
                       (string? (:delta_b64 res)) (decode-b64 (:delta_b64 res))
                       :else nil)
             hdr (when raw (parse-delta-header raw))]
         (if (and raw hdr)
           (cond-> {:ok true
                    :pane-id (:pane-id hdr)
                    :bytes raw
                    :header hdr}
             (contains? res :table) (assoc :table (:table res)))
           {:ok false :error "invalid frame bytes"}))))))

(def ^:private reply-cap
  "Kaj answers a control command from a 64 KiB buffer and cuts a longer reply
  off at its end, so a reply this long may be missing its last lines."
  65536)

(defn- text-lines
  "Kaj's `read` text as lines: one per pane row, the final newline dropped."
  [s]
  (if (= "" s) [] (str/split (str/replace s #"\n\z" "") #"\n" -1)))

(defn history-lines
  "The scrollback rows of a `read <pane> <n>` reply WITH-SB, given the pane's
  `read <pane> 0` reply SCREEN taken about then: WITH-SB is the scrollback
  rows, oldest first, then the same rows as SCREEN, so the history is what
  precedes them. A full-screen app reads no scrollback: []."
  [with-sb screen]
  (let [all (text-lines with-sb)
        k (- (count all) (count (text-lines screen)))]
    (if (pos? k) (subvec all 0 k) [])))

(defn pane-history
  "Up to N of PANE-ID's scrollback rows as plain text, oldest first (kaj
  keeps colors on screen only): {:ok true :lines [...]}. Kaj cuts replies at
  64 KiB, so a cut reply asks again for about as many rows as came back."
  ([pane-id n] (pane-history (socket-path) pane-id n))
  ([path pane-id n]
   (if-not (valid-pane-id? pane-id)
     {:ok false :error "invalid pane-id"}
     (let [read! (fn [k] (send-raw path (str "read " pane-id " " k)))
           as-text (fn [{:keys [bytes]}] (String. ^bytes bytes "UTF-8"))
           error (fn [r] (or (when-not (:bytes r) r)
                             (let [t (as-text r)]
                               (when (str/starts-with? t "{")
                                 (merge {:ok false} (try (json/parse-string t true) (catch Exception _ nil)))))))
           scr (read! 0)]
       (or (error scr)
           (let [screen-n (count (text-lines (as-text scr)))]
             (loop [k (max 0 (min 10000 (long n)))]
               (let [r (read! k)]
                 (or (error r)
                     (if (and (>= (alength ^bytes (:bytes r)) reply-cap) (pos? k))
                       ;; the rows that fit, less the screen's and the cut one
                       (recur (max 0 (min (dec k) (- (count (text-lines (as-text r))) screen-n 2))))
                       {:ok true :pane-id (parse-long (str pane-id))
                        :lines (history-lines (as-text r) (as-text scr))}))))))))))

(defn send-input!
  "Forward UTF-8 / VT key bytes to PANE-ID's PTY via `kaj ctl input <id> <b64>`."
  ([pane-id text] (send-input! (socket-path) pane-id text))
  ([path pane-id text]
   (cond
     (not (valid-pane-id? pane-id)) {:ok false :error "invalid pane-id"}
     (not (string? text)) {:ok false :error "invalid text"}
     (> (count text) 2048) {:ok false :error "input too large"}
     :else
     (let [b64 (.encodeToString (Base64/getEncoder) (.getBytes ^String text "UTF-8"))]
       (send-command path (str "input " pane-id " " b64))))))

(defn paste!
  "Forward UTF-8 paste text to PANE-ID's PTY via `kaj ctl paste <id> <b64>`
  (wraps in DEC ?2004 bracketed paste when active in the pane)."
  ([pane-id text] (paste! (socket-path) pane-id text))
  ([path pane-id text]
   (cond
     (not (valid-pane-id? pane-id)) {:ok false :error "invalid pane-id"}
     (not (string? text)) {:ok false :error "invalid text"}
     (> (count text) 16384) {:ok false :error "paste too large"}
     :else
     (let [b64 (.encodeToString (Base64/getEncoder) (.getBytes ^String text "UTF-8"))]
       (send-command path (str "paste " pane-id " " b64))))))

(defn- normalize-ctl-req
  "Accept either {:op \"tab.select\" :arg 2} or {:cmd \"tab.select 2\"}."
  [req]
  (cond
    (and (map? req) (some? (:op req)))
    {:op (:op req) :arg (:arg req)}
    (and (map? req) (string? (:cmd req)))
    (if (re-find #"[\r\n\u0000]" (:cmd req))
      {:op "" :arg (:cmd req)}
      (let [trimmed (str/trim (:cmd req))
            [op arg] (str/split trimmed #"[ \t]+" 2)]
        {:op op :arg arg}))
    :else req))

(defn ctl!
  ([op] (ctl! (socket-path) op))
  ([path req]
   (let [{:keys [op arg]} (normalize-ctl-req req)
         allowed #{"tab.new" "tab.close" "tab.next" "tab.prev" "tab.select"
                   "tab.move_left" "tab.move_right" "tab.rename" "focus" "checkpoint"}]
     (cond (not (contains? allowed op))
           {:ok false :error (str "unsupported op: " op)}
           (and (some? arg) (re-find #"[\r\n\u0000]" (str arg)))
           {:ok false :error "invalid arg"}
           :else
           (send-command path (if (some? arg) (str op " " arg) op))))))
