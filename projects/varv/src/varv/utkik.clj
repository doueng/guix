(ns varv.utkik
  "The local utkik daemon as the phone's page uses it: its loopback protocol,
  a compact inbox, one decision in one request, and a stream of changes."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [org.httpkit.server :as server]
            [varv.web.utkik :as view])
  (:import [java.net InetSocketAddress Socket]))

(defn data-dir []
  (or (System/getenv "UTKIK_DATA_DIR")
      (str (fs/path (or (System/getenv "XDG_DATA_HOME")
                        (fs/path (System/getProperty "user.home") ".local" "share"))
                    "utkik"))))

(defn call
  "Sends {:command COMMAND :args ARGS} to the local utkik daemon over loopback
  EDN using its owner token. Returns {:ok ...} or {:error kw :message str}."
  [dir command args]
  (let [pf (fs/path dir "port")
        tf (fs/path dir "token")]
    (if-not (and (fs/exists? pf) (fs/exists? tf))
      {:error :down :message "utkik daemon is not running"}
      (try
        (let [port (parse-long (str/trim (slurp (str pf))))
              token (str/trim (slurp (str tf)))]
          (with-open [sock (doto (Socket.)
                             (.connect (InetSocketAddress. "127.0.0.1" (int port)) 2000)
                             (.setSoTimeout 10000))
                      out (io/writer (.getOutputStream sock))
                      in (io/reader (.getInputStream sock))]
            (.write out (pr-str {:command command :args (or args {}) :token token
                                 :id (format "varv-web-%d-%08x" (System/currentTimeMillis) (rand-int Integer/MAX_VALUE))}))
            (.write out "\n")
            (.flush out)
            (if-let [line (.readLine in)]
              (edn/read-string line)
              {:error :down :message "utkik closed connection"})))
        (catch java.io.IOException e
          {:error :down :message (ex-message e)})))))

;; Reading

(def ^:private cut-sections
  "The sections that grow without end, so a page gets their first rows only."
  #{:unread :quiet :snoozed :archived})

(defn- row [{:keys [meta cards preview] :as t}]
  (let [ask (first (filter view/live-card? cards))]
    (into {} (filter (comp some? val))
          (assoc (select-keys t [:id :source :handle :title :project :work-state :trouble :updated-at
                                 :status :unread :badge :snoozed-until :archived-at])
                 :preview (when preview (subs preview 0 (min 200 (count preview))))
                 :ticket (some-> (:ticket meta) (select-keys [:id :tier :phase]))
                 :ask (some-> ask (select-keys [:kind :severity :text]))))))

(defn inbox
  "utkik's sections as compact rows, {:ok {:rev :badge :sources :sections}} or
  its error. :rev names the content, so equal inboxes have equal revs."
  [dir {:keys [limit archived? source]}]
  (let [{:keys [ok] :as r} (call dir :sections (cond-> {:include-archived (boolean archived?)}
                                                 source (assoc :source (keyword source))))]
    (if-not ok
      r
      (let [body {:badge (:badge ok)
                  :sources (:sources ok)
                  :sections (vec (for [{:keys [bucket title threads]} (:sections ok)
                                       :let [n (count threads)
                                             kept (if (cut-sections bucket) (min n limit) n)]]
                                   {:section bucket :title title :total n :more (< kept n)
                                    :threads (mapv row (take kept threads))}))}]
        {:ok (assoc body :rev (Integer/toHexString (hash (json/generate-string body))))}))))

(def ^:private messages-shown 60)

(defn thread
  "Thread ID whole, with its ticket when it is one. The kaj token that jumps
  to its pane stays on this machine."
  [dir id]
  (let [{t :ok :as r} (call dir :thread {:id id})]
    (if-not t
      r
      (let [ticket (when-let [u (get-in t [:meta :ticket :id])] (:ok (call dir :ticket {:id u})))]
        {:ok (cond-> (-> t
                         (update :jump select-keys [:kind :thread :worker])
                         (update :messages #(vec (take-last messages-shown %))))
               ticket (assoc :ticket ticket))}))))

(defn- card-of [{:keys [cards]} id] (some #(when (= id (:id %)) %) cards))

(def ^:private evidence-bytes (* 64 1024))

(defn evidence
  "The start of the text file that card CARD of thread ID names as evidence.
  The page names the card and never the path, so it can read nothing else."
  [dir id card]
  (let [{t :ok :as r} (call dir :thread {:id id})
        path (some-> (card-of t card) :evidence str str/trim)]
    (cond (nil? t) r
          (str/blank? path) {:error :not-found :message "This card names no evidence"}
          (not (and (fs/absolute? path) (fs/regular-file? path)))
          {:error :not-found :message (str "No file at " path)}
          :else
          (let [bs (with-open [in (io/input-stream path)] (.readNBytes in (inc evidence-bytes)))]
            (if (some zero? (take 8000 bs))
              {:error :invalid :message (str path " is not text")}
              {:ok {:path path :truncated (> (alength bs) evidence-bytes)
                    :text (String. bs 0 (min evidence-bytes (alength bs)) "UTF-8")}})))))

;; Deciding

(def ^:private changed-card
  {:error :stale-version :message "The card changed since you saw it. Read it again, then decide."})

(defn decide!
  "Take one owner decision on VERSION of CARD, the version the page showed.
  A pick or an answer is a draft and a send in utkik; both happen here, so a
  phone that drops off in between leaves no half-made decision. utkik drafts
  on any version, so the draft's own version shows whether the card moved."
  [dir {id :thread :keys [card version action option text until]}]
  (let [{t :ok :as r} (call dir :thread {:id id})
        shown (card-of t card)
        args {:thread id :card card}
        draft-and-send! (fn [command more]
                          (let [{d :ok :as r} (call dir command (merge args more))]
                            (if (nil? d)
                              r
                              (let [sent (if (= (inc version) (:version d))
                                           (call dir :send! (assoc args :version (:version d)))
                                           changed-card)]
                                (when (:error sent) (call dir :discard-draft! args))
                                sent))))]
    (cond (nil? t) r
          (nil? shown) {:error :not-found :message "That card is gone"}
          (not= version (:version shown)) changed-card
          :else (case (some-> action name)
                  "pick" (draft-and-send! :pick! {:option option})
                  "answer" (draft-and-send! :answer! {:text text})
                  "send" (call dir :send! (assoc args :version version))
                  "discard" (call dir :discard-draft! args)
                  "approve" (call dir :approve! (assoc args :version version))
                  ("accept" "defer") (call dir :triage! (cond-> (assoc args :version version :decision action)
                                                          until (assoc :until until)))
                  ;; utkik checks no version on a defer or a dismissal, as neither
                  ;; sends anything, so only the read above guards them.
                  "dismiss" (call dir :dismiss! args)
                  {:error :invalid :message (str "No such decision: " (pr-str action))}))))

;; Streaming

(defonce ^:private streams
  ;; {dir {channel subscriber}}. A dir present here has a thread following it.
  (atom {}))

(def ^:private wait-s
  "How long one wait on utkik lasts. Each ends in a ping, so it stays under
  the page's quiet-ms."
  5)

(def ^:private settle-ms
  "utkik commits in bursts while agents work; a burst is pushed as one change."
  500)

(defn- send-event! [ch event data]
  (server/send! ch (str "event: " event "\ndata: " (json/generate-string data) "\n\n") false))

(defn- push!
  "Bring subscriber SUB up to date. The lock spans the read and the send, so
  an older inbox is never sent after a newer one."
  [read-inbox {:keys [ch opts held]}]
  (locking held
    (let [{now :ok :keys [message]} (read-inbox opts)
          {:keys [inbox told]} @held]
      (cond (nil? now) (do (send-event! ch "down" {:error (or message "utkik did not answer")})
                           (swap! held assoc :told false))
            (= (:rev inbox) (:rev now)) (when-not told (send-event! ch "synced" {:rev (:rev now)}))
            :else (if-let [p (view/patch inbox now)]
                    (send-event! ch "patch" p)
                    (send-event! ch "inbox" now)))
      (when now (reset! held {:inbox now :told true})))))

(defn- push-all! [dir]
  (let [read-inbox (memoize #(inbox dir %))]
    (run! #(push! read-inbox %) (vals (get @streams dir)))))

(defn- follow!
  "Push DIR's changes to its subscribers until there are none. The cursor is
  taken before the inboxes are read, so no commit falls between them."
  [dir]
  (loop [cursor nil]
    (when (seq (get @streams dir))
      (let [{:keys [ok]} (if cursor
                           (call dir :wait {:after cursor :timeout-s wait-s :limit 200})
                           (call dir :ping {}))]
        (cond (nil? ok) (do (push-all! dir) (Thread/sleep 2000))
              (nil? cursor) (push-all! dir)
              (seq (:events ok))
              (let [ids (distinct (keep :thread (:events ok)))]
                (Thread/sleep settle-ms)
                (push-all! dir)
                (doseq [ch (keys (get @streams dir))] (send-event! ch "touched" ids)))
              ;; A deferral or a snooze runs out without an event.
              :else (push-all! dir))
        (doseq [ch (keys (get @streams dir))] (send-event! ch "ping" 1))
        (recur (or (:cursor ok) (:seq ok)))))))

(defn- follower! [dir]
  (doto (Thread. ^Runnable
                 (fn []
                   (when (try (follow! dir) false
                              (catch Throwable e
                                (binding [*out* *err*] (println "varv web: utkik stream:" (str e)))
                                true))
                     (Thread/sleep 1000))
                   ;; Someone may have subscribed after the loop saw nobody.
                   (locking streams
                     (if (seq (get @streams dir)) (follower! dir) (swap! streams dissoc dir))))
                 "varv-utkik-stream")
    (.setDaemon true)
    (.start)))

(defn stream
  "Answer REQUEST with an SSE stream of the inbox under OPTS, starting from
  what the page holds, REV."
  [dir request opts rev]
  (server/as-channel
   request
   {:on-open (fn [ch]
               (server/send! ch {:status 200
                                 :headers {"Content-Type" "text/event-stream"
                                           "Cache-Control" "no-store"
                                           "X-Accel-Buffering" "no"}
                                 :body "retry: 1000\n\n"}
                             false)
               (let [sub {:ch ch :opts opts :held (atom {:inbox {:rev rev} :told false})}
                     following? (locking streams
                                  (let [on? (contains? @streams dir)]
                                    (swap! streams assoc-in [dir ch] sub)
                                    (when-not on? (follower! dir))
                                    on?))]
                 (when following? (future (push! #(inbox dir %) sub)))))
    :on-close (fn [ch _] (swap! streams #(if (contains? % dir) (update % dir dissoc ch) %)))}))
