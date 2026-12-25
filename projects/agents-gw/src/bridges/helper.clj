;; The cold half of agents-gw: everything the phone reads or does that varv already knows how to.
;; It answers through varv's own web handler, called in process, so varv's rules (what jj may
;; rewrite, which card version a decision is for) hold here without a second copy.
;;
;; The gateway starts it when a phone needs it and stops it when none is near. Both pipes carry
;; AMP/1 application frames: type, flags, u16 ticket, u32 length, body. Ticket 0 is a push to
;; every phone. README.md lists the three types only these pipes use.
(ns agents-gw.helper
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [varv.conversation :as conversation]
            [varv.jj :as jj]
            [varv.kaj :as kaj]
            [varv.queue :as queue]
            [varv.super.client :as super]
            [varv.utkik :as utkik]
            [varv.web :as web])
  (:import [java.io BufferedInputStream BufferedOutputStream ByteArrayInputStream FileOutputStream InputStream]
           [java.net HttpURLConnection URI URLEncoder]
           [java.nio ByteBuffer ByteOrder]
           [java.util Base64]
           [java.util.concurrent Executors ExecutorService]))

(def ^:private opcodes
  {:inbox-sub 0x01 :inbox-snapshot 0x02 :inbox-patch 0x03 :thread-get 0x04 :thread-data 0x05
   :decide-cmd 0x06 :decide-ack 0x07 :router-say 0x08 :vent-cmd 0x09 :followup-cmd 0x0A
   :sessions-list 0x10 :transcript-get 0x11 :transcript-delta 0x12 :session-send 0x13
   :kaj-history-get 0x22 :kaj-history-data 0x23 :kaj-table-data 0x24
   :jj-repos 0x30 :jj-log 0x31 :jj-change 0x32 :jj-diff-chunk 0x33 :jj-oplog 0x34 :jj-plan 0x35 :jj-run 0x36
   :docs-list 0x40 :doc-get 0x41 :doc-chunk 0x42
   :heavy-snap 0x50 :heavy-cmd 0x51 :machine-get 0x52 :machine-reboot 0x53
   :biogate-challenge 0x60 :biogate-response 0x61
   ;; Only on these pipes: watch a path, stop watching it, it changed.
   :watch 0xF0 :unwatch 0xF1 :changed 0xF2})
(def ^:private names (into {} (map (fn [[k v]] [v k])) opcodes))
(def ^:private final 2)
(def ^:private error 4)
(def ^:private chunk (* 48 1024))

;; snabb's System/out takes text and spoils bytes above 127.
(def ^:private out (BufferedOutputStream. (FileOutputStream. "/dev/stdout") 65536))

(defn- write-frame! [op flags ticket ^bytes body from n]
  (let [head (doto (.order (ByteBuffer/allocate 8) ByteOrder/LITTLE_ENDIAN)
               (.put (unchecked-byte (opcodes op))) (.put (unchecked-byte flags))
               (.putShort (unchecked-short ticket)) (.putInt (int n)))]
    (locking out
      (.write out (.array head) 0 8)
      (.write out body (int from) (int n))
      (.flush out))))

(def ^:private chunked #{:jj-diff-chunk :doc-chunk :transcript-delta :kaj-history-data})

(defn- send! [op flags ticket ^bytes body]
  (if-not (chunked op)
    (write-frame! op (bit-or flags final) ticket body 0 (alength body))
    (loop [from 0]
      (let [n (min chunk (- (alength body) from))
            end? (= (+ from n) (alength body))]
        (write-frame! op (if end? (bit-or flags final) flags) ticket body from n)
        (when-not end? (recur (+ from n)))))))

(defn- bytes-of [x]
  (cond (bytes? x) x
        (string? x) (.getBytes ^String x "UTF-8")
        :else (.getBytes ^String (json/generate-string x) "UTF-8")))

(defn- push! [op body] (send! op 0 0 (bytes-of body)))

(defn- refuse! [message] (throw (ex-info message {::refused true})))

;; varv's own routes

(def ^:private me "agents-gw")
(def ^:private super-dir (super/super-dir))
(def ^:private utkik-dir (utkik/data-dir))
(def ^:private app (delay (web/handler (conversation/base) (constantly me) super-dir)))

(defn- query [m]
  (str/join "&" (for [[k v] m :when (some? v)] (str (name k) "=" (URLEncoder/encode (str v) "UTF-8")))))

(defn- route
  "The bytes varv answers METHOD URI with, or its refusal thrown."
  [method uri params]
  (let [post? (= :post method)
        {:keys [status body]}
        (@app (cond-> {:uri uri :request-method method
                       :headers {"tailscale-user-login" me "host" me "origin" (str "https://" me)
                                 "content-type" "application/json"}}
                post? (assoc :body (ByteArrayInputStream. (bytes-of params)))
                (not post?) (assoc :query-string (query params))))
        bs (cond (instance? java.io.File body) (fs/read-all-bytes body)
                 (instance? InputStream body) (.readAllBytes ^InputStream body)
                 :else (bytes-of (or body "")))]
    (if (< status 300)
      bs
      (refuse! (or (try (:error (json/parse-string (String. ^bytes bs "UTF-8") true)) (catch Exception _ nil))
                   (str "varv answered " status))))))

(def ^:private ask (partial route :get))
(def ^:private tell (partial route :post))
(defn- parsed [^bytes bs] (json/parse-string (String. bs "UTF-8") true))

(defn- part
  "ID as one segment of a varv path, so that it cannot name another route."
  [re id]
  (if (and (string? id) (re-matches re id)) id (refuse! "No such id")))

;; The inbox

(def ^:private quiet-shown 60)
(def ^:private endless #{:quiet :unread :snoozed :archived})

(defn- thread-row [bucket {:keys [preview cards] :as t}]
  (assoc (select-keys t [:id :source :handle :title :updated-at :unread])
         :bucket bucket
         :preview (some-> preview (subs 0 (min 200 (count preview))))
         :cards (filterv #(#{:open :drafted "open" "drafted"} (:state %)) cards)))

;; Its own answers may be refusals, as varv's are, and only those are nothing.
(defn- or-nil [f] (try (f) (catch clojure.lang.ExceptionInfo _ nil)))

(defn- read-inbox []
  (let [{:keys [ok message]} (utkik/call utkik-dir :sections {:include-archived false})]
    (if-not ok
      (refuse! (or message "utkik did not answer"))
      {:threads (vec (for [{:keys [bucket threads]} (:sections ok)
                           t (cond->> threads (endless bucket) (take quiet-shown))]
                       (thread-row bucket t)))
       ;; varv's own log is another daemon, whose absence must not hide the inbox.
       :vents (or-nil #(:vents (parsed (ask "/api/vents" {}))))
       :followups (or-nil #(:ok (super/call! super-dir {:command :followups :args {:state :open}})))})))

;; {:rev :threads :vents :followups}; rev follows the clock, so it also rises across restarts.
(def ^:private inbox (atom nil))

;; Whether some phone needs the whole inbox. It stays owed while utkik is down.
(def ^:private snapshot-owed (atom false))

(defn- patch [old next]
  (let [before (into {} (map (juxt :id identity)) (:threads old))
        ids (mapv :id (:threads next))]
    (cond-> {:from (:rev old) :rev (:rev next)
             :threads (filterv #(not= % (before (:id %))) (:threads next))
             :gone (vec (remove (set ids) (keys before)))
             :order ids}
      (not= (:vents old) (:vents next)) (assoc :vents (:vents next))
      (not= (:followups old) (:followups next)) (assoc :followups (:followups next)))))

(defn- refresh!
  "Reads the inbox and pushes all of it when that is owed, else what changed.
  Returns the inbox."
  []
  (locking inbox
    (let [now (read-inbox)
          old @inbox
          next (if (= now (dissoc old :rev))
                 old
                 (assoc now :rev (max (System/currentTimeMillis) (inc (:rev old 0)))))]
      (cond @snapshot-owed (push! :inbox-snapshot next)
            (and old (not= old next)) (push! :inbox-patch (patch old next)))
      (reset! snapshot-owed false)
      (reset! inbox next))))

(defn- follow-inbox!
  "Refreshes after each utkik commit. A wait that runs out refreshes too: a
  snooze ends without an event."
  []
  (loop [cursor nil]
    (let [{:keys [ok]} (if cursor
                         (utkik/call utkik-dir :wait {:after cursor :timeout-s 5 :limit 200})
                         (utkik/call utkik-dir :ping {}))]
      (when-not ok (Thread/sleep 2000)) ; test-hygiene: ok, backs off while utkik is down
      (try (refresh!) (catch Exception _ nil))
      (recur (or (:cursor ok) (:seq ok))))))

(def ^:private following (delay (doto (Thread. ^Runnable follow-inbox! "inbox") (.setDaemon true) (.start))))

;; Both write under the lock, or a patch could overtake the snapshot it follows.

(defn- inbox! [ticket]
  @following
  (locking inbox
    (send! :inbox-snapshot 0 ticket (bytes-of (or @inbox (refresh!))))))

(defn- inbox-since! [since]
  (locking inbox
    (when-not (and @inbox (= since (:rev @inbox))) (reset! snapshot-owed true))
    ;; It tries again when the refresh here fails.
    @following
    (refresh!)))

;; What the gateway watches for this process: {path {:id transcript} or {:repos names}}

(def ^:private watched (atom {}))
(def ^:private transcripts-followed 4)

(defn- watch! [path what]
  (when-not (contains? @watched path)
    (swap! watched assoc path (assoc what :at (System/nanoTime)))
    (push! :watch path)
    (let [old (->> @watched (filter (comp :id val)) (sort-by (comp - :at val)) (drop transcripts-followed) (map key))]
      (doseq [o old] (swap! watched dissoc o) (push! :unwatch o)))))

(defn- transcript [id from]
  (part #"[A-Za-z0-9][\w-]*" id)
  ;; The last message is asked for again: it may have been half written.
  (let [page (parsed (ask (str "/api/agents/" id "/messages") (when (and from (pos? from)) {:after from})))
        newest (str (fs/path (conversation/continuation (conversation/dir (conversation/base) id))))]
    (watch! newest {:id id})
    (when (contains? @watched newest) (swap! watched assoc-in [newest :from] (max 0 (dec (:total page 0)))))
    (assoc page :id id)))

(defn- jj-heads
  "The directory whose files are REPO's operation heads."
  [repo]
  (let [store (fs/path repo ".jj" "repo")]
    (str (fs/path (if (fs/directory? store) store (fs/path repo ".jj" (str/trim (slurp (str store))))) "op_heads" "heads"))))

(defn- repos []
  (let [all (web/jj-repos super-dir)]
    ;; Several names may be one repository.
    (doseq [[path named] (group-by val all)] (watch! (jj-heads path) {:repos (mapv key named)}))
    all))

(defn- changed! [path]
  (let [{:keys [id repos from]} (@watched path)]
    (cond id (push! :transcript-delta (transcript id from))
          repos (doseq [repo repos] (push! :jj-oplog {:repo repo :changed true})))))

;; Requests

(defn- jj-diff! [ticket {:keys [repo commit path]}]
  (let [dir (or (get (web/jj-repos super-dir) repo) (refuse! (str "No jj repo " repo)))
        proc (jj/diff-process dir commit path)]
    (try
      (loop [sent 0]
        (let [buf (.readNBytes ^InputStream (:out proc) chunk) n (alength buf)]
          (cond (zero? n) (write-frame! :jj-diff-chunk final ticket buf 0 0)
                (>= sent jj/diff-cap) (send! :jj-diff-chunk 0 ticket (bytes-of "\n[the rest of this diff is not shown]\n"))
                :else (do (write-frame! :jj-diff-chunk 0 ticket buf 0 n) (recur (+ sent n))))))
      (finally (p/destroy-tree proc)))))

(defn- heavy! [{:keys [verb id place]}]
  (case verb
    "stop" (tell "/api/heavy/stop" {:id id :place place})
    "cancel" (tell "/api/heavy/cancel" {:id id :place place})
    "first" (let [q (first (filter #(= place (:place %)) (:places (queue/phone-view (queue/snapshot :all? false)))))]
              (tell "/api/heavy/move" {:id id :place place :before (:id (first (remove #(= id (:id %)) (:waiting q))))}))
    (refuse! (str "No such verb " verb))))

(defn- decide! [{:keys [cmd_id thread card action] :as body}]
  (let [answer (if card
                 (utkik/decide! utkik-dir (dissoc body :cmd_id))
                 (case action
                   "read" (utkik/call utkik-dir :read! {:thread thread})
                   "archive" (utkik/call utkik-dir :archive! {:thread thread})
                   {:message (str "No such decision: " action)}))]
    (when-not (contains? answer :ok)
      (refuse! (or (:message answer) (some-> (:error answer) name) "utkik refused")))
    (future (or-nil refresh!))
    {:cmd_id cmd_id :ok true}))

(defn- session-send! [{:keys [id text files]}]
  (try (tell (str "/api/agents/" (part #"[A-Za-z0-9][\w-]*" id) "/messages")
             {:text text :images (mapv #(.encodeToString (Base64/getEncoder) (fs/read-all-bytes %)) files)})
       (finally (run! fs/delete-if-exists files))))

;; Biogate tells nobody of a request, so its loopback page is asked, as its own page does.

(def ^:private biogate (or (System/getenv "AGENTS_GW_BIOGATE") "http://127.0.0.1:8444"))
(def ^:private biogate-ms 15000)

(defn- http [method path & [body]]
  (let [c ^HttpURLConnection (.openConnection (.toURL (URI. (str biogate path))))]
    (doto c (.setRequestMethod method) (.setConnectTimeout 500) (.setReadTimeout 1000))
    (when body
      (.setDoOutput c true)
      (with-open [o (.getOutputStream c)] (.write o (.getBytes ^String (json/generate-string body) "UTF-8"))))
    (when (= 200 (.getResponseCode c))
      (with-open [in (.getInputStream c)] (json/parse-string (slurp in) true)))))

(defn- follow-biogate! []
  (loop [shown nil]
    (Thread/sleep 1000) ; test-hygiene: ok, biogate has no event to wait on
    (let [{:keys [id summary challenge_b64u] :as q} (try (http "GET" "/api/pending") (catch Exception _ nil))]
      (when (and q (not= id shown))
        (push! :biogate-challenge {:id (str id) :command summary :nonce challenge_b64u
                                   :host (str/trim (slurp "/etc/hostname"))
                                   :expires (+ biogate-ms (System/currentTimeMillis))}))
      (recur (or id shown)))))

(defn- biogate-answer!
  "The gateway has checked the phone's signature before this; biogate checks it again against its pinned key."
  [{:keys [id approve signature]}]
  (part #"\d+" id)
  (cond approve (if (http "POST" (str "/api/approve-signed/" id) {:signature signature})
                  {:ok true}
                  (refuse! "Biogate did not accept the approval"))
        (http "POST" (str "/api/deny/" id)) {:ok true}
        :else (refuse! "That request is over")))

(defn- answer
  "[opcode body] for request OP."
  [op {:keys [id cmd_id verb] :as body}]
  (case op
    :thread-get [:thread-data (let [{:keys [ok message]} (utkik/thread utkik-dir id)]
                                (or ok (refuse! (or message "No such thread"))))]
    :decide-cmd [:decide-ack (decide! body)]
    :router-say [op (tell "/api/super/say" {:id cmd_id :text (:text body)})]
    :vent-cmd [op (tell (str "/api/vents/" (part #"v\d+" id) "/" (part #"close|followup" verb)) {:by "phone"})]
    :followup-cmd [op (tell (str "/api/super/followups/" (part #"f\d+" id) "/" (part #"accept|defer|dismiss" verb)) {:id cmd_id})]
    :sessions-list [op (ask "/api/agents" {})]
    :transcript-get [:transcript-delta (transcript id (:from body))]
    :session-send [op (session-send! body)]
    :kaj-history-get [:kaj-history-data (kaj/pane-history (:pane body) (min 10000 (or (:lines body) 1000)))]
    :kaj-table-data [op (or (kaj/read-pane-table (:pane body)) (refuse! "This pane shows no table"))]
    :jj-repos [op (do (repos) (ask "/api/jj/repos" {}))]
    :jj-log [op (ask "/api/jj/log" body)]
    :jj-change [op (ask "/api/jj/change" body)]
    :jj-oplog [op (ask "/api/jj/oplog" body)]
    :jj-plan [op (tell "/api/jj/plan" body)]
    :jj-run [op (tell "/api/jj/run" (dissoc body :cmd_id))]
    :docs-list [op (ask "/api/docs" {})]
    :doc-get [:doc-chunk (ask "/docs/view" {:path (:path body)})]
    :heavy-snap [op (ask "/api/heavy" {})]
    :heavy-cmd [op (heavy! body)]
    :machine-get [op (ask "/api/machine" {})]
    :machine-reboot [op (tell "/api/machine/reboot" body)]
    :biogate-response [op (biogate-answer! body)]
    (refuse! "Not something this laptop answers")))

(defn- catch-up!
  "Pushes what a phone may have missed of what OP follows."
  [op {:keys [id from since]}]
  (case op
    :inbox-sub (inbox-since! since)
    :transcript-get (push! :transcript-delta (transcript id from))
    :jj-repos (doseq [repo (keys (repos))] (push! :jj-oplog {:repo repo :changed true}))))

(defn- reply-op [op] ({:inbox-sub :inbox-snapshot :thread-get :thread-data :decide-cmd :decide-ack :transcript-get :transcript-delta
                       :kaj-history-get :kaj-history-data :doc-get :doc-chunk} op op))

(defn- handle [op ticket ^bytes raw]
  (try
    (if (= :changed op)
      (changed! (String. raw "UTF-8"))
      (let [body (if (zero? (alength raw)) {} (parsed raw))]
        (cond (zero? ticket) (catch-up! op body)
              (= :jj-diff-chunk op) (jj-diff! ticket body)
              (= :inbox-sub op) (inbox! ticket)
              :else (let [[reply x] (answer op body)] (send! reply 0 ticket (bytes-of x))))))
    (catch Throwable e
      (when-not (zero? ticket)
        (when-not (or (::refused (ex-data e)) (:error (ex-data e)))
          (binding [*out* *err*] (println "agents-gw helper:" op (str e))))
        (send! (reply-op op) error ticket
               (bytes-of (cond-> {:error (or (ex-message e) (str e))}
                           (= :decide-cmd op) (assoc :cmd_id (:cmd_id (try (parsed raw) (catch Exception _ nil)))))))))))

(defn -main []
  (doto (Thread. ^Runnable follow-biogate! "biogate") (.setDaemon true) (.start))
  (let [in (BufferedInputStream. System/in 65536)
        ^ExecutorService pool (Executors/newFixedThreadPool 8)]
    ;; The gateway closes the pipe to stop this process.
    (loop []
      (let [head (.readNBytes in 8)]
        (when (= 8 (alength head))
          (let [b (.order (ByteBuffer/wrap head) ByteOrder/LITTLE_ENDIAN)
                op (names (bit-and 0xFF (.get b 0)))
                ticket (bit-and 0xFFFF (.getShort b 2))
                raw (.readNBytes in (.getInt b 4))]
            (.execute pool #(binding [*out* *err*] (handle op ticket raw)))
            (recur)))))
    (System/exit 0)))

(when (= *file* (System/getProperty "babashka.file")) (-main))
