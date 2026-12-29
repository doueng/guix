(ns varv.web
  "The phone's window on live sessions. It serves the page in src/varv/web/ on
  loopback and Tailscale publishes it to the tailnet. Sending here reaches an
  agent with a shell, so every request must come through Tailscale from this
  node's owner, and a POST must come from the page itself."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.conversation :as conversation]
            [varv.docs :as docs]
            [varv.inbox :as inbox]
            [varv.jj :as jj]
            [varv.kaj :as kaj]
            [varv.machine :as machine]
            [varv.proofroom :as proofroom]
            [varv.queue :as queue]
            [varv.super.client :as super]
            [varv.super.host :as host]
            [varv.utkik :as utkik]
            [varv.version :as version]
            [varv.wake :as wake]
            [varv.web-assets :as assets]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [org.httpkit.server :as server]))

(def ^:private port 8766)
(def ^:private https-port 8443)
(def ^:private page-size 80)
(def ^:private max-text 100000)
(def ^:private max-images 8)
(def ^:private max-body (* 64 1024 1024))

(defn prompt-text
  "The person's words in a saved user message, without skill text or varv notes."
  [content]
  (let [after-skills (last (str/split content #"</skill>" -1))]
    (str/trim (str/replace-first (str/trim after-skills) #"^\[varv\] .*\n+" ""))))

(defn mail-parts
  "A user message's TEXT as {:text} with the person's words, and :origin, the
  place they wrote from, when the controller delivered it as mail: `[Mail
  0000007010-o7010] o7010 [phone] words`, or before that `o12 (Jev: request
  0.93) [emacs] words`."
  [text]
  (if-let [[_ origin words] (re-matches #"(?s)(?:\[Mail [^\]\n]*\]\s*)?o\d+\s+(?:\([^)\n]*\)\s+)?\[([\w-]+)\][ \t]*\n?(.*)" text)]
    {:origin origin :text (str/trim words)}
    {:text text}))

(defn- view
  [i {:keys [role content tool_calls tool_call_id]}]
  (let [text (str content)]
    (case role
      "user" (let [parts (inbox/parts (prompt-text text))]
               (merge parts (mail-parts (:text parts)) {:i i :role role}))
      "tool" {:i i :role role :text text :call tool_call_id}
      {:i i :role role :text text
       :calls (mapv (fn [{:keys [id function]}]
                      {:id id :name (:name function)
                       :code (let [args (:arguments function)]
                               (or (try (:code (json/parse-string args true)) (catch Exception _ nil)) args))})
                    tool_calls)})))

(def ^:private cache
  "Each transcript's parsed messages by path, the `cache-size` used last. A
  transcript only grows, so its size says whether the entry is current."
  (atom {}))

(def ^:private cache-size 32)

(defn- cache! [dir entry]
  (swap! cache (fn [c]
                 (let [c (assoc c dir entry)]
                   (if (> (count c) cache-size)
                     (dissoc c (key (apply min-key (comp :used val) c)))
                     c)))))

(defn- read-from
  [f from]
  (with-open [raf (java.io.RandomAccessFile. (str f) "r")]
    (let [n (- (.length raf) from)
          buf (byte-array (max 0 n))]
      (.seek raf from)
      (.readFully raf buf)
      (let [end (loop [i (dec (alength buf))]
                  (cond (neg? i) 0 (= 10 (aget buf i)) (inc i) :else (recur (dec i))))
            text (String. buf 0 (int end) "UTF-8")]
        [(into [] (comp (remove str/blank?) (map #(json/parse-string % true))) (str/split-lines text))
         (+ from end)]))))

(defn- messages-of
  [dir]
  (let [f (conversation/file dir :messages)
        size (if (fs/exists? f) (fs/size f) 0)
        {:keys [read messages] :as entry} (get @cache dir)
        read (or read 0)]
    (if (and entry (= size read))
      (do (cache! dir (assoc entry :used (System/nanoTime)))
          messages)
      (try
        (let [[added end] (if (and entry (< read size))
                            (read-from f read)
                            (if (pos? size) (read-from f 0) [[] 0]))
              messages (if (and entry (< read size)) (into messages added) added)]
          (cache! dir {:read end :messages messages :used (System/nanoTime)})
          messages)
        (catch Exception _
          messages)))))

(defn- conversation [root]
  (into [] (mapcat messages-of) (conversation/chain root)))

(defn- title [messages]
  (let [text (some #(when (= "user" (:role %))
                       (let [prompt (prompt-text (str (:content %)))]
                         (when-not (str/starts-with? prompt "[varv]") (:text (inbox/parts prompt)))))
                    messages)
        line (str/replace (str text) #"\s+" " ")]
    (subs line 0 (min 80 (count line)))))

(defn agents
  "The live sessions among the conversations in ROOT, oldest first."
  [root]
  (vec (for [dir (sort (map str (.listFiles (fs/file root))))
             :when (fs/exists? (fs/path dir "agent.json"))
             :let [{:keys [project busy] :as live} (inbox/agent dir)]
             :when live]
         {:id (str (fs/file-name dir)) :project (str (fs/file-name project)) :busy (boolean busy)
          :title (title (messages-of dir))})))

(defn- mail-view
  [{:keys [id text]}]
  (assoc (inbox/parts text) :id id))

(defn- unseen
  [messages pending]
  (let [shown (set (for [m (take-last 50 messages) :when (= "user" (:role m))]
                     (prompt-text (str (:content m)))))]
    (mapv mail-view (remove #(shown (str/trim (:text %))) pending))))

(defn page
  "Conversation ROOT from index AFTER on, or else the page before index BEFORE,
  or else its last page."
  [root {:keys [after before]}]
  (let [messages (conversation root)
        total (count messages)
        [start end] (cond after [(min after total) total]
                          before [(max 0 (- before page-size)) (min before total)]
                          :else [(max 0 (- total page-size)) total])]
    {:total total
     :busy (boolean (:busy (inbox/agent root)))
     :pending (unseen messages (inbox/pending root))
     :messages (mapv (fn [i] (view i (nth messages i))) (range start end))}))

(defn- owner
  []
  (let [status (json/parse-string (:out (p/shell {:out :string :err :string :continue true}
                                                 "tailscale" "status" "--json")) true)]
    (get-in status [:User (keyword (str (get-in status [:Self :UserID]))) :LoginName])))

(defn- json-response
  [status body]
  {:status status :headers {"Content-Type" "application/json"
                            "Cache-Control" "private, no-cache"}
   :body (json/generate-string body)})

(def ^:private csp
  (str "default-src 'none'; script-src 'self' 'wasm-unsafe-eval' " (assets/script-hash assets/boot-script) "; "
       "style-src 'self'; font-src 'self'; img-src 'self' data:; connect-src 'self' wss:; frame-src 'self'; worker-src 'self'; manifest-src 'self'; "
       "base-uri 'none'; form-action 'none'; frame-ancestors 'none'"))

(defn- asset
  [{:keys [uri query-string] :as request}]
  (when-let [entry (assets/lookup uri)]
    (assets/respond request entry
                    {"Content-Security-Policy" csp
                     "Cache-Control" (if (and query-string (str/starts-with? query-string "v="))
                                       "private, max-age=31536000, immutable"
                                       "no-cache")})))

(defn- same-origin? [{:keys [headers]}]
  (and (= (headers "origin") (str "https://" (headers "host")))
       (str/starts-with? (str (headers "content-type")) "application/json")))

(defn- query [{:keys [query-string]}]
  (into {} (for [[_ k v] (re-seq #"(after|before)=(\d+)" (str query-string))]
             [(keyword k) (parse-long v)])))

(defn- jpeg
  [encoded]
  (let [image (try (.decode (java.util.Base64/getDecoder) (str encoded))
                   (catch IllegalArgumentException _ nil))]
    (when (and image (< 3 (alength image))
               (= [-1 -40 -1] [(aget image 0) (aget image 1) (aget image 2)]))
      image)))

(defn- send-message [super-dir root request]
  (let [{:keys [text images]} (json/parse-string (slurp (:body request)) true)
        text (str/trim (str text))
        photos (mapv jpeg images)]
    (cond (not (same-origin? request)) (json-response 403 {:error "Cross-origin request"})
          (and (str/blank? text) (empty? photos)) (json-response 400 {:error "Empty message"})
          (> (count text) max-text) (json-response 413 {:error "Message too long"})
          (> (count photos) max-images) (json-response 413 {:error "Too many images"})
          (some nil? photos) (json-response 400 {:error "Not a JPEG image"})
          :else (let [m (inbox/send! root text photos)]
                  (future (host/poke! super-dir))
                  (json-response 202 (mail-view m))))))

(defn- image [root file]
  (let [f (fs/file root "images" file)]
    (if (and (re-matches #"[0-9a-f-]+\.jpg" file) (fs/exists? f))
      {:status 200 :body f
       :headers {"Content-Type" "image/jpeg" "Cache-Control" "private, max-age=604800"}}
      (json-response 404 {:error "No such image"}))))

(defn- saved
  [conversations id]
  (when (and id (re-matches #"[A-Za-z0-9][\w-]*" id))
    (let [d (conversation/dir conversations id)]
      (when (conversation/saved? d) d))))

(defn- api [conversations super-dir {:keys [uri request-method] :as request}]
  (let [[_ id file] (re-matches #"/api/agents/([^/]+)/(?:messages|images/([^/]+))" uri)
        valid-id? (boolean (and id (re-matches #"[A-Za-z0-9][\w-]*" id)))
        root (when valid-id?
               (let [d (conversation/dir conversations id)]
                 (cond (inbox/agent d) d
                       (= :get request-method) (saved conversations id))))]
    (cond (and (= uri "/api/agents") (= :get request-method)) (json-response 200 (agents conversations))
          (nil? root) (json-response 404 {:error "No such session"})
          file (if (= :get request-method) (image root file) (json-response 405 {:error "Method not allowed"}))
          (= :get request-method) (json-response 200 (page root (query request)))
          (= :post request-method) (send-message super-dir root request)
          :else (json-response 405 {:error "Method not allowed"}))))

(def ^:dynamic *doc-state-dir*
  "Override directory for per-doc widget state (nil uses docs/default-state-dir)."
  nil)

(defn- doc-state-dir []
  (or *doc-state-dir* (docs/default-state-dir)))

(def ^:private doc-csp
  "A doc runs its own inline script and style, reaches nothing else, and is
  sandboxed to an opaque origin, so it cannot call the API as the page."
  (str "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; font-src data:; "
       "base-uri 'none'; form-action 'none'; frame-ancestors 'self'; "
       "sandbox allow-scripts allow-popups allow-popups-to-escape-sandbox"))

(def ^:private doc-reader-bridge
  "Injected into every sandboxed doc iframe. Provides reader TOC/zoom sync and
  the dual-way window.varv widget API (state, send, download) mediated strictly
  over window.parent.postMessage so the iframe keeps an opaque origin."
  (str "<script>(function(){"
       "var pending={},seq=0,subs=[],cur={version:0,state:null},meta={};"
       "var readyRes,readyP=new Promise(function(r){readyRes=r;});"
       "var call=function(type,payload){"
       "var id='v'+(++seq);"
       "return new Promise(function(resolve,reject){"
       "pending[id]={resolve:resolve,reject:reject};"
       "try{window.parent.postMessage(Object.assign({type:type,id:id},payload||{}),'*');}"
       "catch(err){delete pending[id];reject(err);}"
       "});};"
       "var emit=function(v,s){cur={version:v||0,state:s===undefined?null:s};"
       "subs.slice().forEach(function(fn){try{fn(cur.state,cur.version);}catch(e){}});};"
       "window.varv={"
       "ready:readyP,"
       "get meta(){return meta;},"
       "state:{"
       "get:function(){return cur;},"
       "refresh:function(){return call('varv-doc-state-refresh',{});},"
       "set:function(next,opts){return call('varv-doc-state-set',{state:next,expectedVersion:opts&&opts.expectedVersion});},"
       "subscribe:function(fn){if(typeof fn==='function')subs.push(fn);return function(){subs=subs.filter(function(f){return f!==fn;});};}"
       "},"
       "send:function(msg){"
       "var p=(typeof msg==='string')?{text:msg}:(msg&&typeof msg==='object'?msg:{text:String(msg)});"
       "return call('varv-doc-send',{text:p.text||'',action:p.action||null,data:p.data===undefined?null:p.data});"
       "},"
       "download:function(filename,content,mime){"
       "return call('varv-doc-download',{filename:String(filename||'export.txt'),content:String(content==null?'':content),mime:String(mime||'text/plain;charset=utf-8')});"
       "}"
       "};"
       "var hs=function(){return Array.prototype.slice.call(document.querySelectorAll('h2')).map(function(el,i){return{idx:i,text:(el.textContent||'').trim()};}).filter(function(h){return h.text;});};"
       "var sendHeadings=function(){try{window.parent.postMessage({type:'varv-doc-headings',headings:hs()},'*');}catch(e){}};"
       "if(document.readyState==='loading')document.addEventListener('DOMContentLoaded',sendHeadings);else sendHeadings();"
       "window.addEventListener('message',function(e){"
       "var d=e&&e.data;if(!d||typeof d!=='object')return;"
       "if(d.type==='varv-doc-zoom'){var s=Number(d.scale);if(s>=0.5&&s<=2.0)document.documentElement.style.zoom=String(s);}"
       "else if(d.type==='varv-doc-jump'){var el=document.querySelectorAll('h2')[d.idx];if(el)el.scrollIntoView({behavior:'smooth',block:'start'});}"
       "else if(d.type==='varv-doc-init'){meta=d.meta||{};emit(d.version,d.state);if(readyRes){readyRes({meta:meta,version:cur.version,state:cur.state});readyRes=null;}}"
       "else if(d.type==='varv-doc-state'){emit(d.version,d.state);}"
       "else if(d.type==='varv-doc-reply'&&d.id&&pending[d.id]){"
       "var p=pending[d.id];delete pending[d.id];"
       "if(d.ok){if(typeof d.version==='number')emit(d.version,d.state);p.resolve(d.result!==undefined?d.result:{ok:true,version:d.version,state:d.state});}"
       "else{p.reject(new Error(d.error||'Request failed'));}"
       "}"
       "});})();</script>"))

(defn- inject-doc-bridge [^String html]
  (if (re-find #"(?i)</body>" html)
    (str/replace-first html #"(?i)</body>" (str/re-quote-replacement (str doc-reader-bridge "</body>")))
    (str html doc-reader-bridge)))

(defn- doc-path-param [query-string]
  (some-> (re-find #"(?:^|&)path=([^&]*)" (str query-string)) second
          (java.net.URLDecoder/decode "UTF-8")))

(defn- doc-page
  [roots {:keys [query-string request-method]}]
  (let [path (doc-path-param query-string)
        doc (when path (docs/find-doc roots path))]
    (cond (not= :get request-method) (json-response 405 {:error "Method not allowed"})
          (nil? doc) (json-response 404 {:error "No such doc"})
          :else {:status 200
                 :headers {"Content-Type" "text/html; charset=utf-8"
                           "X-Content-Type-Options" "nosniff"
                           "Content-Security-Policy" doc-csp
                           "Referrer-Policy" "no-referrer"
                           "Cache-Control" "no-cache"}
                 :body (java.io.ByteArrayInputStream.
                        (.getBytes ^String (inject-doc-bridge (slurp (fs/file path))) "UTF-8"))})))

(defn- doc-state-api
  [roots {:keys [query-string request-method body] :as request}]
  (let [path (doc-path-param query-string)
        doc (when path (docs/find-doc roots path))]
    (cond
      (nil? doc) (json-response 404 {:error "No such doc"})
      (= :get request-method)
      (json-response 200 (docs/read-state (doc-state-dir) (:path doc)))
      (= :put request-method)
      (cond
        (not (same-origin? request)) (json-response 403 {:error "Cross-origin request"})
        :else
        (let [raw (try (slurp body) (catch Exception _ ""))
              parsed (try (json/parse-string raw true) (catch Exception _ ::bad))]
          (cond
            (> (count (.getBytes ^String raw "UTF-8")) (+ docs/max-state-bytes 4096))
            (json-response 413 {:error "Doc state exceeds 1 MiB limit"})
            (or (= ::bad parsed) (not (map? parsed)) (not (contains? parsed :state)))
            (json-response 400 {:error "PUT /api/docs/state expects JSON {\"state\": ...}"})
            :else
            (try
              (json-response 200 (docs/write-state! (doc-state-dir) (:path doc) (:state parsed)
                                                    (when (contains? parsed :expected-version)
                                                      {:expected-version (:expected-version parsed)})))
              (catch clojure.lang.ExceptionInfo e
                (let [{:keys [error current]} (ex-data e)]
                  (case error
                    :too-large (json-response 413 {:error (ex-message e)})
                    :conflict (json-response 409 {:error (ex-message e) :current current})
                    (json-response 400 {:error (ex-message e)}))))))))
      :else (json-response 405 {:error "Method not allowed"}))))

(defn- format-doc-action [doc {:keys [text action data]}]
  (let [prefix (when (:thread doc) (str (:thread doc) " "))
        hdr (str "[doc " (:title doc) " " (:path doc) "]")
        act (when-not (str/blank? (str action)) (str " action=" action))
        msg (when-not (str/blank? (str text)) (str " " (str/trim (str text))))
        extra (when (some? data) (str "\n" (json/generate-string data)))]
    (str prefix hdr act msg extra)))

(defn- when-super-up
  [f]
  (try (f)
       (catch java.io.IOException _ (json-response 503 {:error "varv super is not running"}))
       (catch clojure.lang.ExceptionInfo e
         (if (= :down (:error (ex-data e)))
           (json-response 503 {:error "varv super is not running"})
           (json-response 400 {:error (ex-message e)})))))

(defn- super-call
  ([dir request ok-status] (super-call dir request ok-status identity))
  ([dir request ok-status shape]
   (when-super-up
    #(let [{:keys [ok error message data]} (super/call! dir request)]
       (cond (nil? error) (json-response ok-status (shape ok))
             (= :stale error) (json-response 409 {:error "stale" :current (:current data) :asks (:asks data)})
             :else (json-response 400 {:error (str (name error) (when message (str ": " message)))}))))))

(defn- doc-send-api
  [roots super-dir utkik-dir {:keys [request-method body] :as request}]
  (cond
    (not= :post request-method) (json-response 405 {:error "Method not allowed"})
    (not (same-origin? request)) (json-response 403 {:error "Cross-origin request"})
    :else
    (let [raw (try (slurp body) (catch Exception _ ""))
          parsed (try (json/parse-string raw true) (catch Exception _ ::bad))]
      (cond
        (> (count raw) max-text) (json-response 413 {:error "Doc action too long"})
        (or (= ::bad parsed) (not (map? parsed))) (json-response 400 {:error "Bad JSON"})
        :else
        (let [doc (when (string? (:path parsed)) (docs/find-doc roots (:path parsed)))
              text (str/trim (str (:text parsed)))
              action (str/trim (str (:action parsed)))]
          (cond
            (nil? doc) (json-response 404 {:error "No such doc"})
            (and (str/blank? text) (str/blank? action)) (json-response 400 {:error "Empty doc action"})
            :else
            (let [formatted (format-doc-action doc parsed)
                  target (keyword (or (:target parsed) "auto"))]
              (if (= :utkik target)
                (let [r (utkik/call utkik-dir :ingest!
                                    {:source "doc" :actor "owner" :kind "explicit"
                                     :text formatted :async true})]
                  (if (contains? r :ok)
                    (json-response 202 (assoc (:ok r) :ok true :delivered-to "utkik"))
                    (json-response (if (= :down (:error r)) 503 400)
                                   {:error (or (:message r) (some-> (:error r) name) "utkik error")})))
                (super-call super-dir
                            {:command :say!
                             :id (or (not-empty (str (:id parsed))) (str "doc-" (java.util.UUID/randomUUID)))
                             :args {:text formatted :origin :phone}}
                            202
                            #(assoc (if (map? %) % {}) :ok true :delivered-to "super"))))))))))

(def ^:private row-keys
  "What the page shows of a thread in the list (app.cljs row-view and the
  thread's header). The thread's own request brings the rest."
  [:id :title :line :status :execution :unread :updated-at :came-back :model :final-preview :now])

(defn- light-list
  [answer]
  (let [row (fn [t] (cond-> (select-keys t row-keys)
                      (not (#{:on-you :stuck "on-you" "stuck"} (:status t))) (dissoc :line)))
        trim-items (fn [items]
                     (mapv (fn [{:keys [item] :as it}]
                             (assoc (select-keys it [:kind :id :thread :thread-title :text])
                                    :item (select-keys item [:stopped :severity :why :brief :evidence :due :imported :by])))
                           items))]
    (-> answer
        (update :sections (fn [ss] (mapv (fn [s] (update s :threads #(mapv row %))) ss)))
        (update :needs-you trim-items)
        (cond-> (contains? answer :backlog) (update :backlog trim-items)))))

(defn- picks?
  [picks]
  (and (map? picks) (every? (fn [[k v]] (and (keyword? k) (string? v))) picks)))

(defn- shown
  [{:keys [query-string]}]
  (when-let [[_ q] (re-find #"(?:^|&)shown=([^&]*)" (str query-string))]
    (vec (for [[_ k v] (re-seq #"(T\d+):([a-z-]+)" q)] [k (keyword v)]))))

(defonce ^:private streams (atom {}))

(defonce ^:private dir-cache (atom {}))

(def ^:private cache-ttl-ms
  "Maximum age of a cached inbox snapshot without a commit (for time-based
  due follow-ups / overdue checks)."
  5000)

(def ^:private push-coalesce-ms
  "Server-side micro-coalesce window for rapid commit bursts before pushing
  deltas to streaming phones."
  25)

(defn- current-rev [dir]
  (or (get-in @dir-cache [dir :rev]) 1))

(defn- bump-rev! [dir]
  (get-in (swap! dir-cache update dir
                 (fn [m] (assoc (or m {}) :rev (inc (or (:rev m) 1)) :entries {})))
          [dir :rev]))

(defonce ^:private stream-opened
  {:watch (wake/waker) :ping (wake/waker)})

(def ^:private no-stream-ms
  "How long a stream's thread sleeps at a time while no page streams."
  3600000)

(def ^:private ping-ms
  "How often the stream pings: often enough that Tailscale keeps the HTTP/2
  stream warm and the phone detects a silent drop in 15 s (app.cljs quiet-ms)."
  6000)

(defn- broadcast!
  [dir message]
  (doseq [ch (keys (get @streams dir))]
    (server/send! ch message false)))

(defn- broadcast-legacy!
  [dir message]
  (doseq [[ch {:keys [push?]}] (get @streams dir) :when (not push?)]
    (server/send! ch message false)))

(defn- parse-inbox-opts
  [q]
  (let [lim (when-let [s (:limit q)]
              (when (re-matches #"\d{1,5}" s)
                (max 1 (min 10000 (parse-long s)))))]
    {:limit lim
     :archived? (not= "0" (:archived q))
     :compact? (= "1" (:compact q))}))

(defn- fetch-inbox-entry
  [dir {:keys [limit archived? compact?] :as opts}]
  (let [rev (current-rev dir)
        now (System/currentTimeMillis)
        k [limit archived? compact?]
        hit (get-in @dir-cache [dir :entries k])]
    (if (and hit (= rev (:rev hit)) (< (- now (:at hit)) cache-ttl-ms))
      {:ok hit}
      (let [args (cond-> {}
                   limit (assoc :limit limit)
                   (false? archived?) (assoc :include-archived false)
                   compact? (assoc :compact true))
            {:keys [ok error message data]} (super/call! dir {:command :sections :args args})]
        (if error
          {:error error :message message :data data}
          (let [shaped (cond-> (light-list ok)
                         compact? (assoc :rev rev))
                json-str (json/generate-string shaped)
                e (assets/entry (.getBytes ^String json-str "UTF-8") "application/json")
                cached (assoc e :rev rev :at (System/currentTimeMillis) :data shaped :json json-str)]
            (when (= rev (current-rev dir))
              (swap! dir-cache assoc-in [dir :entries k] cached))
            {:ok cached}))))))

(defn- respond-cached-json
  [request {:keys [json bytes gzip etag]}]
  (let [headers {"Cache-Control" "private, no-cache" "ETag" etag "Vary" "Accept-Encoding"}]
    (cond (assets/not-modified? request etag)
          {:status 304 :headers headers}
          (and (assets/accepts-gzip? request) (>= (alength ^bytes bytes) 1400))
          {:status 200 :headers (assoc headers "Content-Type" "application/json" "Content-Encoding" "gzip")
           :body (java.io.ByteArrayInputStream. gzip)}
          :else
          {:status 200 :headers (assoc headers "Content-Type" "application/json")
           :body json})))

(defn- rows-by-id [inbox]
  (into {} (for [{:keys [threads]} (:sections inbox) t threads] [(:id t) t])))

(defn- sections-shape [inbox]
  (mapv (fn [{:keys [section title total more threads]}]
          (cond-> {:section section :title title :ids (mapv :id threads)}
            (some? total) (assoc :total total)
            (some? more) (assoc :more more)))
        (:sections inbox)))

(defn inbox-patch
  "Compute a compact delta from PREV inbox to CURR inbox, or nil when a full
  snapshot is preferable (no prev or > 12 rows changed). Returns :noop when
  nothing visible changed."
  [prev curr]
  (when prev
    (let [old-rows (rows-by-id prev)
          new-rows (rows-by-id curr)
          upsert (into {} (for [[id row] new-rows
                                :when (not= row (get old-rows id))]
                            [id row]))
          old-shape (sections-shape prev)
          new-shape (sections-shape curr)
          same-meta? (and (= (:badge prev) (:badge curr))
                          (= (:vents-open prev) (:vents-open curr))
                          (= (:router prev) (:router curr))
                          (= (:needs-you prev) (:needs-you curr))
                          (= (:backlog prev) (:backlog curr)))]
      (cond (and same-meta? (empty? upsert) (= old-shape new-shape))
            :noop
            (<= (count upsert) 12)
            {:base-rev (:rev prev)
             :rev (:rev curr)
             :badge (:badge curr)
             :vents-open (:vents-open curr)
             :router (:router curr)
             :needs-you (:needs-you curr)
             :backlog (:backlog curr)
             :sections new-shape
             :upsert upsert}
            :else nil))))

(defn- push-thread!
  [dir {:keys [ch last-thread-hash]} thread-id force?]
  (try
    (when-let [t (:ok (super/call! dir {:command :thread :args {:id thread-id :events true}}))]
      (let [s (json/generate-string t)
            h (hash s)]
        (when (or force? (not= h @last-thread-hash))
          (reset! last-thread-hash h)
          (server/send! ch (str "event: thread\ndata: " s "\n\n") false))))
    (catch Exception _ nil)))

(defn- push-subscriber!
  [dir {:keys [ch lock closed limit archived? thread last-rev last-inbox] :as sub} initial?]
  (locking lock
    (when-not @closed
      (try
        (let [{:keys [ok]} (fetch-inbox-entry dir {:limit limit :archived? archived? :compact? true})]
          (when ok
            (let [{:keys [rev data json]} ok
                  prev @last-inbox
                  c-rev @last-rev]
              (cond
                (and initial? (= c-rev rev))
                (do (reset! last-inbox data)
                    (server/send! ch (str "id: " rev "\nevent: synced\ndata: {\"rev\":" rev "}\n\n") false))

                (not initial?)
                (let [p (inbox-patch prev data)]
                  (reset! last-rev rev)
                  (reset! last-inbox data)
                  (cond (= :noop p)
                        nil
                        (map? p)
                        (server/send! ch (str "id: " rev "\nevent: patch\ndata: " (json/generate-string p) "\n\n") false)
                        :else
                        (server/send! ch (str "id: " rev "\nevent: inbox\ndata: " json "\n\n") false)))

                :else
                (do (reset! last-rev rev)
                    (reset! last-inbox data)
                    (server/send! ch (str "id: " rev "\nevent: inbox\ndata: " json "\n\n") false)))
              (when thread
                (push-thread! dir sub thread initial?)))))
        (catch Exception _ nil)))))

(defn- notify-stream-change!
  [dir]
  (bump-rev! dir)
  (broadcast-legacy! dir "event: changed\ndata: 1\n\n")
  (when (some :push? (vals (get @streams dir)))
    (let [schedule? (atom false)]
      (swap! dir-cache update dir
             (fn [m]
               (if (:coalescing m)
                 m
                 (do (reset! schedule? true)
                     (assoc (or m {}) :coalescing true)))))
      (when @schedule?
        (future
          (try
            (Thread/sleep push-coalesce-ms)
            (swap! dir-cache assoc-in [dir :coalescing] false)
            (doseq [sub (vals (get @streams dir)) :when (:push? sub)]
              (push-subscriber! dir sub false))
            (catch Throwable _
              (swap! dir-cache assoc-in [dir :coalescing] false))))))))

(def router-id
  "The Router's conversation, as varv.super registers and opens it."
  "router")

(defn- mark
  [conversations id]
  (let [root (conversation/dir conversations id)
        f (conversation/file (conversation/continuation root) :messages)
        a (fs/file (conversation/file root :agent))]
    [(if (fs/exists? f) (fs/size f) 0) (.lastModified a) (.length a)]))

(def ^:private watch-ms 150)

(defn- watched-convs
  [dir]
  (set (keep :conv (vals (get @streams dir)))))

(defn watch-router!
  "Tell the pages streaming the controller under SUPER-DIR, with an SSE
  `transcript` event, each time the Router (or a client's watched session)
  under CONVERSATIONS writes or its turn starts or ends, so its view updates
  without polling. Only looks while a page listens, and sleeps until one opens
  a stream. Returns a function that stops it."
  [conversations super-dir]
  (let [running (atom true)]
    (doto (Thread. #(loop [marks {}]
                      (when @running
                        (if (seq (get @streams super-dir))
                          (Thread/sleep watch-ms)
                          (wake/wait! (:watch stream-opened) no-stream-ms))
                        (recur (if (seq (get @streams super-dir))
                                 (reduce (fn [acc id]
                                           (let [prev (get marks id)
                                                 now (try (mark conversations id) (catch Exception _ prev))]
                                             (when (and prev (not= now prev))
                                               (broadcast! super-dir (str "event: transcript\ndata: " id "\n\n")))
                                             (assoc acc id now)))
                                         {} (watched-convs super-dir))
                                 {})))))
      (.setDaemon true) (.start))
    #(reset! running false)))

(defn ping!
  "Ping the pages streaming the controller under SUPER-DIR every ping-ms, which
  keeps Tailscale's proxy from closing an idle stream and tells the page the
  stream is alive. Sleeps while no page streams. Returns a function that
  stops it."
  [super-dir]
  (let [running (atom true)]
    (doto (Thread. #(while @running
                      (if (seq (get @streams super-dir))
                        (do (Thread/sleep ping-ms)
                            (broadcast! super-dir "event: ping\ndata: 1\n\n"))
                        (wake/wait! (:ping stream-opened) no-stream-ms))))
      (.setDaemon true) (.start))
    #(reset! running false)))

(defn- stream
  [dir request]
  (let [q (into {} (for [pair (str/split (str (:query-string request)) #"&")
                         :let [[k v] (str/split pair #"=" 2)]
                         :when (seq k)]
                     [(keyword (java.net.URLDecoder/decode k "UTF-8"))
                      (java.net.URLDecoder/decode (str v) "UTF-8")]))
        push? (= "1" (:push q))
        lim (or (when-let [s (:limit q)] (when (re-matches #"\d{1,5}" s) (max 1 (min 10000 (parse-long s))))) 60)
        archived? (not= "0" (:archived q))
        thread (when (and (:thread q) (re-matches #"T\d+" (:thread q))) (:thread q))
        conv (when (and (:conv q) (re-matches #"[A-Za-z0-9][\w-]*" (:conv q))) (:conv q))
        client-rev (or (some-> (get-in request [:headers "last-event-id"]) str/trim (#(when (re-matches #"\d+" %) (parse-long %))))
                       (when-let [s (:rev q)] (when (re-matches #"\d+" s) (parse-long s))))]
    (server/as-channel
     request
     {:on-open (fn [ch]
                 (let [sub {:ch ch :lock (Object.) :closed (atom false)
                            :push? push? :limit lim :archived? archived?
                            :thread thread :conv conv
                            :last-rev (atom client-rev) :last-inbox (atom nil)
                            :last-thread-hash (atom nil)}]
                   (swap! streams assoc-in [dir ch] sub)
                   (run! wake/poke! (vals stream-opened))
                   (server/send! ch {:status 200
                                     :headers {"Content-Type" "text/event-stream"
                                               "Cache-Control" "no-store"
                                               "X-Accel-Buffering" "no"}
                                     :body (if push? "retry: 1000\n\n" "retry: 3000\n\n")}
                                 false)
                   (when push?
                     (future (push-subscriber! dir sub true)))))
      :on-close (fn [ch _]
                  (when-let [sub (get-in @streams [dir ch])]
                    (reset! (:closed sub) true))
                  (swap! streams update dir dissoc ch))})))

(defn- promoted
  [followups]
  (group-by #(second (re-find #"^Vent (v\d+)\b" (str (:brief %)))) followups))

(defn- super-ok!
  [dir request]
  (let [{:keys [ok error message]} (super/call! dir request)]
    (when error (throw (ex-info (str (name error) (when message (str ": " message))) {:error error})))
    ok))

(def ^:private harness-project "varv")

(defn- vent-project
  [dir id]
  (let [f (some #(when (= id (:id %)) %) (super-ok! dir {:command :followups}))]
    (when (and (some key (promoted [f]))
               (empty? (:workers (super-ok! dir {:command :thread :args {:id (:thread f)}})))
               (contains? (super-ok! dir {:command :projects}) harness-project))
      harness-project)))

(defn- super-api
  [dir {:keys [uri request-method] :as request}]
  (let [[_ id verb] (re-matches #"/api/super/threads/(T\d+)(?:/(reply|approve|dismiss|archive|read|draft|discard-draft))?" uri)
        body (when (= :post request-method)
               (try (json/parse-string (slurp (:body request)) true) (catch Exception _ ::bad)))]
    (cond (= uri "/api/super/stream")
          (if (= :get request-method) (stream dir request) (json-response 405 {:error "Method not allowed"}))
          (and (= uri "/api/super/threads") (= :get request-method))
          (if-let [sh (shown request)]
            (super-call dir {:command :sections :args {:shown sh}} 200 light-list)
            (let [q (into {} (for [pair (str/split (str (:query-string request)) #"&")
                                   :let [[k v] (str/split pair #"=" 2)]
                                   :when (seq k)]
                               [(keyword (java.net.URLDecoder/decode k "UTF-8"))
                                (java.net.URLDecoder/decode (str v) "UTF-8")]))]
              (when-super-up
               #(let [{:keys [ok error message data]} (fetch-inbox-entry dir (parse-inbox-opts q))]
                  (cond (nil? error) (respond-cached-json request ok)
                        (= :stale error) (json-response 409 {:error "stale" :current (:current data) :asks (:asks data)})
                        :else (json-response 400 {:error (str (name error) (when message (str ": " message)))}))))))
          (re-matches #"/api/super/followups/(?:batch|f\d+)/(accept|defer|dismiss)" uri)
          (let [[_ target verb] (re-matches #"/api/super/followups/(batch|f\d+)/(accept|defer|dismiss)" uri)
                ids (if (= "batch" target)
                      (when (and (sequential? (:ids body)) (seq (:ids body)) (every? #(and (string? %) (re-matches #"f\d+" %)) (:ids body)))
                        (vec (:ids body)))
                      [target])]
            (cond (not= :post request-method) (json-response 405 {:error "Method not allowed"})
                  (not (same-origin? request)) (json-response 403 {:error "Cross-origin request"})
                  (= ::bad body) (json-response 400 {:error "Bad JSON"})
                  (not (string? (:id body))) (json-response 400 {:error (str "A " verb " needs an id")})
                  (empty? ids) (json-response 400 {:error "Batch triage needs a non-empty list of follow-up ids"})
                  (> (count (str (:reason body) (:brief body))) max-text) (json-response 413 {:error "Too long"})
                  :else (when-super-up #(super-call dir {:command (if (= "accept" verb) :accept-followups! :triage-followups!) :id (:id body)
                                                         :args (case verb
                                                                 "accept" (let [project (vent-project dir (first ids))]
                                                                            (cond-> {:ids ids}
                                                                              project (assoc :project project)
                                                                              (string? (:brief body)) (assoc :brief (:brief body))
                                                                              (string? (:workflow body)) (assoc :workflow (keyword (:workflow body)))))
                                                                 "defer" (cond-> {:ids ids :to :deferred}
                                                                           (string? (:until body)) (assoc :until (:until body))
                                                                           (string? (:after body)) (assoc :after (:after body)))
                                                                 "dismiss" (cond-> {:ids ids :to :dismissed}
                                                                             (not (str/blank? (str (:reason body)))) (assoc :reason (str (:reason body)))))}
                                         202))))
          (= uri "/api/super/say")
          (cond (not= :post request-method) (json-response 405 {:error "Method not allowed"})
                (not (same-origin? request)) (json-response 403 {:error "Cross-origin request"})
                (= ::bad body) (json-response 400 {:error "Bad JSON"})
                (str/blank? (str (:text body))) (json-response 400 {:error "Empty message"})
                (> (count (str (:text body))) max-text) (json-response 413 {:error "Message too long"})
                :else (super-call dir {:command :say! :id (:id body) :args {:text (str/trim (str (:text body))) :origin :phone}} 202))
          (nil? id) (json-response 404 {:error "Not found"})
          (and (= :get request-method) (nil? verb))
          (when-super-up
           #(let [thread (super/call! dir {:command :thread :args {:id id :events true}})]
              (cond (nil? (:ok thread)) (json-response 404 {:error "No such thread"})
                    :else (json-response 200 (:ok thread)))))
          (not= :post request-method) (json-response 405 {:error "Method not allowed"})
          (not (same-origin? request)) (json-response 403 {:error "Cross-origin request"})
          (= ::bad body) (json-response 400 {:error "Bad JSON"})
          (= "reply" verb)
          (let [{:keys [picks answers note asks-version]} body]
            (cond (> (count (str note)) max-text) (json-response 413 {:error "Note too long"})
                  (not (or (nil? answers) (picks? answers))) (json-response 400 {:error "Answers map an ask id to text"})
                  (some #(> (count %) max-text) (vals answers)) (json-response 413 {:error "Answer too long"})
                  (not (string? (:id body))) (json-response 400 {:error "A reply needs an id"})
                  (not (or (nil? picks) (picks? picks))) (json-response 400 {:error "Picks map an ask id to an option id"})
                  :else (let [answers (into {} (keep (fn [[k v]] (when-not (str/blank? v) [(name k) (str/trim v)]))) answers)]
                          (super-call dir {:command :reply! :id (:id body)
                                           :args (cond-> {:thread id :asks-version asks-version
                                                          :picks (into {} (map (fn [[k v]] [(name k) v])) picks)
                                                          :note (str/trim (str note))}
                                                   (seq answers) (assoc :answers answers))}
                                      202))))
          (= "draft" verb)
          (let [{:keys [ask option answer note]} body]
            (cond (> (count (str note)) max-text) (json-response 413 {:error "Note too long"})
                  (> (count (str answer)) max-text) (json-response 413 {:error "Answer too long"})
                  (and (some? ask) (not (and (string? ask) (or (string? option) (string? answer))))) (json-response 400 {:error "A pick names its ask and option, an answer its ask and text"})
                  (and (nil? ask) (not (string? note))) (json-response 400 {:error "A draft change is a pick, an answer or a note"})
                  :else (super-call dir {:command :draft! :args (cond-> {:thread id}
                                                                  (and ask (string? option)) (assoc :pick [ask option])
                                                                  (and ask (string? answer)) (assoc :answer [ask answer])
                                                                  (string? note) (assoc :note note))} 200)))
          (= "read" verb)
          (super-call dir {:command :read! :args {:threads [id] :read (not (false? (:read body)))}} 200)
          (= "approve" verb)
          (if (and (string? (:id body)) (every? (comp string? body) [:ask :revision :evidence-sha]))
            (super-call dir {:command :approve! :id (:id body)
                             :args {:thread id :ask (:ask body) :revision (:revision body) :evidence-sha (:evidence-sha body)}}
                        202)
            (json-response 400 {:error "An approval names its id, ask, revision and evidence-sha"}))
          (not (string? (:id body))) (json-response 400 {:error (str "A " verb " needs an id")})
          :else (super-call dir {:command (keyword (str verb "!")) :id (:id body) :args {:thread id}} 202))))

(defn- params
  [{:keys [query-string]}]
  (into {} (for [pair (str/split (str query-string) #"&")
                 :let [[k v] (str/split pair #"=" 2)]
                 :when (seq k)]
             [(keyword (java.net.URLDecoder/decode k "UTF-8")) (java.net.URLDecoder/decode (str v) "UTF-8")])))

(def ^:private vent-keys
  [:id :at :from :thread :text :status :note :by :of :closed-at :kind :area :count :sightings])

(defn- vents-view
  [vents followups status limit]
  (let [{open true closed false} (group-by #(= "open" (:status %)) vents)
        by-vent (promoted followups)]
    {:open (count open)
     :vents (vec (for [v (take limit (concat (rseq (vec open))
                                             (when (= "all" status)
                                               (sort-by #(or (some-> (:closed-at %) java.time.Instant/parse) java.time.Instant/EPOCH)
                                                        #(compare %2 %1) closed))))
                       :let [f (last (by-vent (:id v)))]]
                   (cond-> (select-keys v vent-keys)
                     f (assoc :followup (select-keys f [:id :state])))))}))

(defn- vent-followup
  [{:keys [id at from thread text note]}]
  (let [line (str/replace (str/trim text) #"\s+" " ")
        title (str "Fix vent " id ": " (re-find #"^.{0,120}" line))]
    {:title (if (<= (count line) 120) title (str (str/replace title #"\s+\S*$" "") "…"))
     :why (str from " reported it" (when thread (str " on " thread)) " at " at ", and it is still open.")
     :brief (str "Vent " id ", from the log of harness problems:\n\n" text
                 (when-not (str/blank? note) (str "\n\nNoted since: " note))
                 "\n\nFind the cause and fix it, then close the vent with (super-close-vent! \"" id
                 "\" \"addressed\" :by \"<thread> <jj change id>\" :link \"<evidence path>\").")
     :severity :medium}))

(defn- all-vents [dir]
  (super-ok! dir {:command :vents :args {:limit Integer/MAX_VALUE}}))

(defn- promote-vent!
  [dir id]
  (let [ok! #(super-ok! dir %)
        v (some #(when (= id (:id %)) %) (all-vents dir))]
    (cond (nil? v) (json-response 404 {:error (str "No vent " id)})
          (not= "open" (:status v)) (json-response 409 {:error (str id " is already " (:status v))})
          :else
          (let [
                n (count (filter #(#{:accepted :dismissed} (:state %)) (get (promoted (ok! {:command :followups})) id)))
                thread (or (:thread v) (ok! {:command :thread! :id (str "vent-thread-" id) :args {:title (str "Vent " id)}}))]
            (json-response 202 {:followup (ok! {:command :file-followup! :id (str "vent-followup-" id "-" n)
                                                :args (assoc (vent-followup v) :thread thread)})})))))

(defn- vents-api
  [dir {:keys [uri request-method] :as request}]
  (let [[_ id verb] (re-matches #"/api/vents/(v\d+)/(close|followup)" uri)
        {:keys [status limit]} (params request)
        status (or (not-empty status) "open")
        limit (if (str/blank? limit) 200 (when (re-matches #"\d{1,9}" limit) (parse-long limit)))
        body (when (and id (= :post request-method))
               (try (json/parse-string (slurp (:body request)) true) (catch Exception _ nil)))
        announced (fn [response]
                    (when (< (:status response) 300) (notify-stream-change! dir))
                    response)]
    (cond (= uri "/api/vents")
          (cond (not= :get request-method) (json-response 405 {:error "Method not allowed"})
                (not (#{"open" "all"} status)) (json-response 400 {:error "status is open or all"})
                (nil? limit) (json-response 400 {:error "limit is a whole number"})
                :else (when-super-up
                       #(json-response 200 (vents-view (all-vents dir) (when (pos? limit) (super-ok! dir {:command :followups})) status limit))))
          (nil? id) (json-response 404 {:error "Not found"})
          (not= :post request-method) (json-response 405 {:error "Method not allowed"})
          (not (same-origin? request)) (json-response 403 {:error "Cross-origin request"})
          (not (map? body)) (json-response 400 {:error "Bad JSON"})
          (= "followup" verb) (when-super-up #(promote-vent! dir id))
          (not (every? #(or (nil? %) (string? %)) (map body [:status :note :by :of])))
          (json-response 400 {:error "status, note, by and of are text"})
          (some #(> (count %) max-text) (map body [:note :by])) (json-response 413 {:error "Note too long"})
          :else (announced (super-call dir {:command :close-vent! :args (assoc (select-keys body [:status :note :by :of]) :id id)}
                                       200 #(select-keys % vent-keys))))))

(defn jj-repos
  "The jj repos the jj tab offers, name to path: the controller's projects
  under SUPER-DIR that are jj repos, else ~/guix alone when it is down."
  [super-dir]
  (let [projects (try (:ok (super/call! super-dir {:command :projects}))
                      (catch Exception _ nil))
        guix (str (fs/path (fs/home) "guix"))]
    (into (sorted-map)
          (filter (comp jj/repo? val))
          (if (seq projects)
            (for [[n {:keys [repo]}] projects] [(name n) (str repo)])
            [["guix" guix]]))))

(defn- stream-diff
  [repo {:keys [commit path]} request]
  (let [proc (jj/diff-process repo commit path)]
    (server/as-channel
     request
     {:on-open (fn [ch]
                 (server/send! ch {:status 200 :headers {"Content-Type" "text/plain; charset=utf-8"
                                                         "Cache-Control" "private, no-cache"}}
                               false)
                 (future
                   (try
                     (with-open [in (io/reader (:out proc) :encoding "UTF-8")]
                       (let [buf (char-array 65536)]
                         (loop [sent 0]
                           (let [n (.read in buf)]
                             (cond (neg? n) (server/send! ch "" true)
                                   (>= sent jj/diff-cap) (server/send! ch "\n[varv: the rest of this diff is not shown]\n" true)
                                   (server/send! ch (String. buf 0 n) false) (recur (+ sent n)))))))
                     (catch Throwable e
                       (binding [*out* *err*] (println "varv web: jj diff:" (str e))))
                     (finally
                       (server/close ch)
                       (p/destroy-tree proc)))))
      :on-close (fn [_ _] (p/destroy-tree proc))})))

(defn- jj-error
  [e]
  (case (:error (ex-data e))
    :bad-request (json-response 400 {:error (ex-message e)})
    :refused (json-response 409 {:error (ex-message e)})
    :jj (json-response 422 {:error (ex-message e)})
    (throw e)))

(defn- jj-api
  [repos {:keys [uri request-method] :as request}]
  (let [all (repos)
        get? (= :get request-method)
        q (params request)
        body (when (= :post request-method)
               (try (json/parse-string (slurp (:body request)) true) (catch Exception _ ::bad)))
        default (if (contains? all "guix") "guix" (first (keys all)))
        named (not-empty (if get? (:repo q) (when (map? body) (:repo body))))
        repo (get all (or named default))]
    (try
      (cond (= uri "/api/jj/repos")
            (if get?
              (json-response 200 {:repos (vec (for [[n path] all] {:name n :path path})) :default default})
              (json-response 405 {:error "Method not allowed"}))
            (nil? repo) (json-response 404 {:error (if named (str "No jj repo " named) "No jj repo")})
            (and get? (= uri "/api/jj/log"))
            (json-response 200 (assoc (jj/log repo {:revset (:revset q) :from (some-> (:from q) parse-long)
                                                    :limit (some-> (:limit q) parse-long)})
                                      :repo (or named default)))
            (and get? (= uri "/api/jj/change")) (json-response 200 (jj/change repo (:commit q)))
            (and get? (= uri "/api/jj/diff")) (stream-diff repo q request)
            (and get? (= uri "/api/jj/oplog")) (json-response 200 {:ops (jj/op-log repo 40)})
            (not (#{"/api/jj/plan" "/api/jj/run"} uri)) (json-response 404 {:error "Not found"})
            get? (json-response 405 {:error "Method not allowed"})
            (not (same-origin? request)) (json-response 403 {:error "Cross-origin request"})
            (not (map? body)) (json-response 400 {:error "Bad JSON"})
            (= uri "/api/jj/plan") (json-response 200 (jj/plan repo body))
            :else (json-response 200 (assoc (jj/act! repo body) :ok true)))
      (catch clojure.lang.ExceptionInfo e (jj-error e)))))

(def ^:private kaj-ws-max-in-flight 2)
(def ^:private kaj-ws-poll-ms 50)
(def ^:private kaj-ws-status-ticks 10)

(defn kaj-ws-init
  "Initial per-connection WebSocket streaming state for PANE-ID."
  [pane-id]
  {:pane-id (str pane-id)
   :last-gen 0
   :ack-gen 0
   :in-flight 0
   :pending-frame nil
   :last-table-hash ::unset
   :last-status-hash ::unset
   :need-keyframe true
   :closed false})

(defn kaj-ws-on-frame
  "Pure transition for an incoming binary delta FRAME {:bytes :header} on WS STATE.
  Returns [next-state bytes-to-send-or-nil], enforcing <= 2 in-flight frames
  and coalescing intermediate unacked frames."
  [state {:keys [bytes header]}]
  (let [gen (:gen header)]
    (if (or (:closed state) (not (bytes? bytes)) (nil? gen))
      [state nil]
      (let [latest-seen (or (get-in state [:pending-frame :gen]) (:last-gen state))
            changed? (or (:need-keyframe state) (> (long gen) (long latest-seen)))]
        (cond
          (not changed?)
          [state nil]

          (< (:in-flight state) kaj-ws-max-in-flight)
          [(assoc state
                  :last-gen (long gen)
                  :in-flight (inc (:in-flight state))
                  :pending-frame nil
                  :need-keyframe false)
           bytes]

          :else
          [(assoc state
                  :pending-frame {:gen (long gen) :bytes bytes :header header})
           nil])))))

(defn kaj-ws-on-ack
  "Pure transition when the phone acknowledges generation ACK-GEN.
  Returns [next-state flushed-bytes-or-nil]."
  [state ack-gen]
  (let [g (long (or ack-gen 0))
        ack' (max (long (:ack-gen state)) g)
        in-flight' (if (>= ack' (long (:last-gen state)))
                     0
                     (max 0 (dec (long (:in-flight state)))))
        s1 (assoc state :ack-gen ack' :in-flight in-flight')]
    (if-let [{:keys [gen bytes]} (and (not (:closed s1))
                                      (< in-flight' kaj-ws-max-in-flight)
                                      (:pending-frame s1))]
      [(assoc s1
              :last-gen (long gen)
              :in-flight (inc in-flight')
              :pending-frame nil
              :need-keyframe false)
       bytes]
      [s1 nil])))

(defn kaj-ws-on-sub
  "Pure transition switching subscription to PANE-ID (resets gen/window/table)."
  [state pane-id]
  (let [pid (str pane-id)]
    (if (re-matches #"\d+" pid)
      (assoc state
             :pane-id pid
             :last-gen 0
             :ack-gen 0
             :in-flight 0
             :pending-frame nil
             :last-table-hash ::unset
             :need-keyframe true)
      state)))

(defn- kaj-ws-maybe-send-table!
  [ch lock state-atom pane-id tbl]
  (locking lock
    (let [s @state-atom]
      (when (and (not (:closed s))
                 (= pane-id (:pane-id s)))
        (let [th (if (some? tbl) (hash tbl) ::none)
              prev (:last-table-hash s)]
          (when (and (not= th prev)
                     (or (some? tbl) (not= prev ::unset)))
            (swap! state-atom assoc :last-table-hash th)
            (server/send! ch
                          (json/generate-string {:type "table"
                                                 :pane_id (parse-long pane-id)
                                                 :table tbl})
                          false)))))))

(defn- kaj-ws-push-frame!
  [ch lock state-atom]
  (let [pane-id (:pane-id @state-atom)
        frame (kaj/pane-frame-bytes pane-id)]
    (if (:ok frame)
      (do
        (locking lock
          (let [s @state-atom]
            (when (and (not (:closed s))
                       (= pane-id (:pane-id s)))
              (let [[s' to-send] (kaj-ws-on-frame s frame)]
                (reset! state-atom s')
                (when to-send
                  (server/send! ch to-send false))))))
        (let [tbl (if (contains? frame :table)
                    (:table frame)
                    (kaj/read-pane-table pane-id))]
          (kaj-ws-maybe-send-table! ch lock state-atom pane-id tbl)))
      (when-let [tbl (kaj/read-pane-table pane-id)]
        (kaj-ws-maybe-send-table! ch lock state-atom pane-id tbl)))))

(defn- kaj-ws-push-status!
  [ch lock state-atom force?]
  (let [st (kaj/status)]
    (when (:ok st)
      (locking lock
        (let [s @state-atom
              sh (hash st)]
          (when (and (not (:closed s))
                     (or force? (not= sh (:last-status-hash s))))
            (swap! state-atom assoc :last-status-hash sh)
            (server/send! ch (json/generate-string (assoc st :type "status")) false)))))))

(defn- kaj-ws-handler
  [request]
  (let [origin (get-in request [:headers "origin"])
        host (get-in request [:headers "host"])]
    (if (and origin (not= origin (str "https://" host)))
      (json-response 403 {:error "Cross-origin request"})
      (let [pane-id (or (some-> (:query-string request)
                                (->> (re-find #"pane=(\d+)"))
                                second)
                        "1")
            state-atom (atom (kaj-ws-init pane-id))
            lock (Object.)
            waker (wake/waker)]
        (server/as-channel
         request
         {:on-open
          (fn [ch]
            ;; bb's http-kit has neither open? nor websocket?: the request
            ;; says it is an upgrade, and :on-close sets :closed.
            (if (:websocket? request)
              (doto (Thread.
                     (fn []
                       (try
                         (kaj-ws-push-status! ch lock state-atom true)
                         (loop [tick 0]
                           (when-not (:closed @state-atom)
                             (try
                               (kaj-ws-push-frame! ch lock state-atom)
                               (when (and (pos? tick) (zero? (mod tick kaj-ws-status-ticks)))
                                 (kaj-ws-push-status! ch lock state-atom false))
                               (catch Throwable _ nil))
                             (wake/wait! waker kaj-ws-poll-ms)
                             (recur (inc tick))))
                         (catch Throwable _ nil))))
                (.setDaemon true)
                (.start))
              (do
                (server/send! ch {:status 200
                                  :headers {"content-type" "text/event-stream"
                                            "cache-control" "no-cache"}} false)
                (server/send! ch (str "event: frame\ndata: "
                                      (json/generate-string (kaj/pane-frame pane-id))
                                      "\n\n") false))))
          :on-receive
          (fn [ch msg]
            (try
              (let [req (json/parse-string (str msg) true)]
                (case (:type req)
                  "sub"
                  (when (some? (:pane_id req))
                    (locking lock
                      (swap! state-atom kaj-ws-on-sub (:pane_id req)))
                    (kaj-ws-push-frame! ch lock state-atom)
                    (wake/poke! waker))

                  "ack"
                  (do
                    (locking lock
                      (let [[s' flushed] (kaj-ws-on-ack @state-atom (:gen req))]
                        (reset! state-atom s')
                        (when (and flushed (not (:closed @state-atom)))
                          (server/send! ch flushed false))))
                    (wake/poke! waker))

                  "input"
                  (let [pid (if (some? (:pane_id req))
                              (str (:pane_id req))
                              (:pane-id @state-atom))]
                    (kaj/send-input! pid (str (:text req)))
                    (kaj-ws-push-frame! ch lock state-atom)
                    (wake/poke! waker))

                  "paste"
                  (let [pid (if (some? (:pane_id req))
                              (str (:pane_id req))
                              (:pane-id @state-atom))]
                    (kaj/paste! pid (str (:text req)))
                    (kaj-ws-push-frame! ch lock state-atom)
                    (wake/poke! waker))

                  "ctl"
                  (do
                    (kaj/ctl! req)
                    (kaj-ws-push-status! ch lock state-atom true)
                    (wake/poke! waker))

                  "frame"
                  (kaj-ws-push-frame! ch lock state-atom)

                  nil))
              (catch Throwable _ nil)))
          :on-close
          (fn [_ _]
            (swap! state-atom assoc :closed true)
            (wake/poke! waker))})))))

(defn- kaj-api
  [{:keys [uri request-method] :as request}]
  (cond
    (and (= uri "/api/kaj/status") (= :get request-method))
    (json-response 200 (kaj/status))

    (and (= uri "/api/kaj/ws") (= :get request-method))
    (kaj-ws-handler request)

    (and (re-matches #"/api/kaj/pane/\d+/frame" uri) (= :get request-method))
    (let [[_ pid] (re-matches #"/api/kaj/pane/(\d+)/frame" uri)]
      (json-response 200 (kaj/pane-frame pid)))

    (and (re-matches #"/api/kaj/pane/\d+/history" uri) (= :get request-method))
    (let [[_ pid] (re-matches #"/api/kaj/pane/(\d+)/history" uri)
          n (or (some->> (:query-string request) (re-find #"(?:^|&)lines=(\d{1,5})") second parse-long) 1000)]
      (json-response 200 (kaj/pane-history pid n)))

    (= uri "/api/kaj/input")
    (cond (not= :post request-method) (json-response 405 {:error "Method not allowed"})
          (not (same-origin? request)) (json-response 403 {:error "Cross-origin request"})
          :else (let [body (try (json/parse-string (slurp (:body request)) true)
                                (catch Exception _ nil))]
                  (if (and (map? body) (some? (:pane_id body)) (string? (:text body)))
                    (json-response 200 (kaj/send-input! (:pane_id body) (:text body)))
                    (json-response 400 {:error "Invalid JSON body"}))))

    (= uri "/api/kaj/paste")
    (cond (not= :post request-method) (json-response 405 {:error "Method not allowed"})
          (not (same-origin? request)) (json-response 403 {:error "Cross-origin request"})
          :else (let [body (try (json/parse-string (slurp (:body request)) true)
                                (catch Exception _ nil))]
                  (if (and (map? body) (some? (:pane_id body)) (string? (:text body)))
                    (json-response 200 (kaj/paste! (:pane_id body) (:text body)))
                    (json-response 400 {:error "Invalid JSON body"}))))

    (= uri "/api/kaj/ctl")
    (cond (not= :post request-method) (json-response 405 {:error "Method not allowed"})
          (not (same-origin? request)) (json-response 403 {:error "Cross-origin request"})
          :else (let [body (try (json/parse-string (slurp (:body request)) true)
                                (catch Exception _ nil))]
                  (if (map? body)
                    (json-response 200 (kaj/ctl! body))
                    (json-response 400 {:error "Invalid JSON body"}))))

    :else (json-response 404 {:error "Not found"})))

(def ^:dynamic *biogate-url*
  "Loopback HTTP base URL for the local biogate daemon."
  (or (not-empty (System/getenv "VARV_BIOGATE_URL")) "http://127.0.0.1:8767"))

(defn- parse-http-url [base]
  (let [[_ host port-s] (re-matches #"https?://([^:/]+)(?::(\d+))?.*" (str base))]
    [(or host "127.0.0.1") (if port-s (int (parse-long port-s)) 80)]))

(defn- biogate-http! [method path]
  (let [[host port] (parse-http-url *biogate-url*)]
    (with-open [sock (doto (java.net.Socket. ^String host (int port))
                       (.setSoTimeout 1500))]
      (let [out (.getOutputStream sock)]
        (.write out (.getBytes (str method " " path " HTTP/1.1\r\n"
                                    "Host: " host ":" port "\r\n"
                                    "Connection: close\r\n"
                                    "Content-Length: 0\r\n\r\n") "UTF-8"))
        (.flush out)
        (let [raw (slurp (.getInputStream sock))
              [head body] (str/split raw #"\r\n\r\n" 2)
              status (some-> head (str/split #"\r\n" 2) first (str/split #"\s+") second parse-long)]
          {:status (or status 502) :body (or body "")})))))

(defn- request-hostname [request]
  (when-let [h (get-in request [:headers "host"])]
    (first (str/split (str h) #":"))))

(defn- biogate-api
  [{:keys [uri request-method] :as request}]
  (cond
    (and (= uri "/api/biogate/pending") (= :get request-method))
    (try
      (let [{:keys [status body]} (biogate-http! "GET" "/api/pending")]
        (cond
          (= 200 status)
          (let [p (json/parse-string (or body "{}") true)
                host (or (not-empty (:rp_id p)) (request-hostname request))
                approve-url (when (and host (:id p))
                              (str "https://" host ":8446/approve/" (:id p)))]
            (json-response 200 {:pending (cond-> p approve-url (assoc :approve-url approve-url))}))
          (= 404 status) (json-response 200 {:pending nil})
          :else (json-response 200 {:pending nil :error (str "biogate status " status)})))
      (catch Exception _
        (json-response 200 {:pending nil :offline true})))

    (re-matches #"/api/biogate/deny/\d+" uri)
    (cond
      (not= :post request-method) (json-response 405 {:error "Method not allowed"})
      (not (same-origin? request)) (json-response 403 {:error "Cross-origin request"})
      :else
      (let [id (last (str/split uri #"/"))]
        (try
          (let [{:keys [status]} (biogate-http! "POST" (str "/api/deny/" id))]
            (if (< status 400)
              (json-response 200 {:ok true :id id})
              (json-response 502 {:error (str "biogate status " status)})))
          (catch Exception e
            (json-response 503 {:error (str "biogate unreachable: " (ex-message e))})))))

    :else (json-response 404 {:error "Not found"})))

(defn- machine-api
  [{:keys [uri request-method] :as request}]
  (cond (and (= uri "/api/machine") (= :get request-method)) (json-response 200 (machine/state))
        (not= uri "/api/machine/reboot") (json-response 404 {:error "Not found"})
        (not= :post request-method) (json-response 405 {:error "Method not allowed"})
        (not (same-origin? request)) (json-response 403 {:error "Cross-origin request"})
        :else (try (json-response 202 (assoc (machine/request-reboot!) :ok true))
                   (catch clojure.lang.ExceptionInfo e (json-response 503 {:error (ex-message e)})))))

(defn- heavy-api
  [{:keys [uri request-method] :as request}]
  (let [verb ({"/api/heavy/move" :move "/api/heavy/cancel" :cancel "/api/heavy/stop" :stop} uri)
        body (when (and verb (= :post request-method))
               (try (json/parse-string (slurp (:body request)) true) (catch Exception _ nil)))]
    (cond (and (= uri "/api/heavy") (= :get request-method)) (json-response 200 (queue/phone-view (queue/snapshot :all? false)))
          (nil? verb) (json-response 404 {:error "Not found"})
          (not= :post request-method) (json-response 405 {:error "Method not allowed"})
          (not (same-origin? request)) (json-response 403 {:error "Cross-origin request"})
          (not (map? body)) (json-response 400 {:error "Bad JSON"})
          :else (try (queue/act! verb body)
                     (json-response 200 {:ok true})
                     (catch clojure.lang.ExceptionInfo e
                       (if-let [status ({:bad-request 400 :no-place 404 :gone 409} (:error (ex-data e)))]
                         (json-response status {:error (ex-message e)})
                         (throw e)))))))

(def ^:private utkik-allowed-posts
  #{:ingest! :set-accept-mode! :desk! :signal! :ping :policy :state})

(defn- utkik-api
  [dir {:keys [uri request-method] :as request}]
  (let [body #(let [b (try (json/parse-string (slurp (:body request)) true) (catch Exception _ nil))]
                (when (map? b) b))
        reply (fn [r]
                (if (contains? r :ok)
                  (json-response 200 (:ok r))
                  (json-response (case (:error r) :down 503 :not-found 404 :unauthorized 401
                                   :policy-rejected 403
                                   (:stale-version :not-open :already-dispatched) 409
                                   400)
                                 {:error (or (:message r) (some-> (:error r) name) "utkik error")
                                  :code (some-> (:error r) name)})))]
    (cond
      (and (= uri "/api/utkik/state") (= :get request-method))
      (reply (utkik/state dir))

      (and (= uri "/api/utkik/events") (= :get request-method))
      (utkik/stream dir request)

      (and (= uri "/api/utkik/policy") (= :get request-method))
      (reply (utkik/policy dir))

      (and (= uri "/api/utkik/loops") (= :get request-method))
      (reply (utkik/loops dir))

      (and (= :get request-method) (re-matches #"^/api/utkik/loops/(L\d+)/step/(\d+)$" uri))
      (let [[_ lid idx-s] (re-matches #"^/api/utkik/loops/(L\d+)/step/(\d+)$" uri)]
        (reply (utkik/loop-artifact dir lid idx-s)))

      (#{"/api/utkik/desk" "/api/utkik/signal" "/api/utkik/cmd" "/api/utkik/loops/run"} uri)
      (cond (not= :post request-method) (json-response 405 {:error "Method not allowed"})
            (not (same-origin? request)) (json-response 403 {:error "Cross-origin request"})
            :else (let [b (body)]
                    (cond (nil? b) (json-response 400 {:error "Bad JSON"})
                          (= uri "/api/utkik/desk") (reply (utkik/desk! dir b))
                          (= uri "/api/utkik/signal") (reply (utkik/signal! dir b))
                          (= uri "/api/utkik/loops/run") (reply (utkik/run-loop! dir b))
                          :else (let [cmd (some-> (:command b) str keyword)]
                                  (if (contains? utkik-allowed-posts cmd)
                                    (reply (utkik/call dir cmd (or (:args b) {})))
                                    (json-response 403 {:error (str "Disallowed command " cmd)}))))))

      :else (json-response 404 {:error "Not found"}))))

(defn- valid-local-token?
  "Constant-time check of X-Varv-Token against SUPER-DIR/token for native
  loopback clients (e.g. Zig sgtg2 Proofroom). Rejected whenever Origin header
  is present so browser pages cannot bypass Tailscale/same-origin checks."
  [super-dir headers]
  (when (and super-dir (nil? (headers "origin")))
    (when-let [given (not-empty (str (headers "x-varv-token")))]
      (let [f (fs/path super-dir "token")]
        (when (fs/regular-file? f)
          (let [want (str/trim (slurp (str f)))]
            (and (not (str/blank? want))
                 (java.security.MessageDigest/isEqual
                  (.getBytes given "UTF-8")
                  (.getBytes want "UTF-8")))))))))

(defn- proofroom-api
  [super-dir conversations repos local-ok? {:keys [uri request-method query-string] :as request}]
  (let [parse-body #(let [b (try (json/parse-string (slurp (:body request)) true) (catch Exception _ nil))]
                      (when (map? b) b))
        q-param (fn [k]
                  (some->> query-string
                           (re-find (re-pattern (str "(?:^|&)" k "=([^&]+)")))
                           second
                           (#(java.net.URLDecoder/decode % "UTF-8"))))
        post-ok? (or (same-origin? request)
                     (and local-ok?
                          (str/starts-with? (str (get-in request [:headers "content-type"])) "application/json")))
        reply (fn [r & [ok-status]]
                (if (contains? r :ok)
                  (json-response (or ok-status 200) (:ok r))
                  (json-response (case (:error r)
                                   :not-found 404
                                   :stale 409
                                   :unauthorized 401
                                   (:frozen :deny-frozen :deny-inferred-cap :need-seal :deny-unbound) 403
                                   400)
                                 {:error (or (:message r) (some-> (:error r) name) "proofroom error")
                                  :code (some-> (:error r) name)})))]
    (cond
      (and (= uri "/api/proofroom/state") (= :get request-method))
      (let [lim (or (some-> (q-param "limit") parse-long) 28)]
        (reply (proofroom/state-view super-dir (repos) :limit lim)))

      (and (= uri "/api/proofroom/diff") (= :get request-method))
      (let [tid (q-param "id")
            file (q-param "file")]
        (if (and tid (re-matches #"T\d+" tid))
          (reply (proofroom/diff-view super-dir (repos) tid file))
          (json-response 400 {:error "Missing id=T<n>"})))

      (and (= uri "/api/proofroom/chat") (= :get request-method))
      (let [tid (q-param "id")]
        (if (and tid (re-matches #"T\d+" tid))
          (reply (proofroom/chat-view super-dir conversations tid))
          (json-response 400 {:error "Missing id=T<n>"})))

      (and (= uri "/api/proofroom/xray") (= :get request-method))
      (let [tid (q-param "id")]
        (if (and tid (re-matches #"T\d+" tid))
          (reply (proofroom/xray-view super-dir conversations tid))
          (json-response 400 {:error "Missing id=T<n>"})))

      (#{"/api/proofroom/capture" "/api/proofroom/choose" "/api/proofroom/land"
         "/api/proofroom/unland" "/api/proofroom/brief" "/api/proofroom/bay"
         "/api/proofroom/freeze" "/api/proofroom/chat"} uri)
      (cond (not= :post request-method) (json-response 405 {:error "Method not allowed"})
            (not post-ok?) (json-response 403 {:error "Cross-origin request"})
            :else (let [b (parse-body)]
                    (if-not b
                      (json-response 400 {:error "Bad JSON"})
                      (case uri
                        "/api/proofroom/capture" (reply (proofroom/capture! super-dir b) 202)
                        "/api/proofroom/choose" (reply (proofroom/choose! super-dir b) 202)
                        "/api/proofroom/land" (reply (proofroom/land! super-dir b) 202)
                        "/api/proofroom/unland" (reply (proofroom/unland! super-dir b) 200)
                        "/api/proofroom/brief" (reply (proofroom/patch-brief! super-dir b) 202)
                        "/api/proofroom/bay" (reply (proofroom/open-bay! super-dir (repos) b) 200)
                        "/api/proofroom/freeze" (reply (proofroom/set-frozen! (:frozen b)) 200)
                        "/api/proofroom/chat" (reply (proofroom/chat-send! super-dir b) 202)))))

      :else (json-response 404 {:error "Not found"}))))

(defn handler
  "The app for the conversations under CONVERSATIONS, open to tailnet user OWNER,
  a function so that a slow Tailscale start does not stick. SUPER-DIR is the
  controller's directory for the inbox. DOC-ROOTS, a function, gives the roots
  `varv.docs` lists and serves explainers from; JJ-REPOS, a function, the repos
  of the jj tab by name (`jj-repos`). UTKIK-DIR is the utkik daemon's directory."
  ([conversations owner super-dir] (handler conversations owner super-dir docs/roots))
  ([conversations owner super-dir doc-roots] (handler conversations owner super-dir doc-roots #(jj-repos super-dir)))
  ([conversations owner super-dir doc-roots repos] (handler conversations owner super-dir doc-roots repos (utkik/data-dir)))
  ([conversations owner super-dir doc-roots repos utkik-dir]
   (super/on-change! super-dir ::stream #(notify-stream-change! super-dir))
   (fn [{:keys [uri headers] :as request}]
     (let [login (headers "tailscale-user-login")
           local-ok? (valid-local-token? super-dir headers)]
       (try
         (assets/compress
          request
          (cond (not (or local-ok? (and login (= login (owner))))) (json-response 403 {:error "Tailnet owner only"})
                (str/starts-with? uri "/api/super/") (super-api super-dir request)
                (str/starts-with? uri "/api/proofroom/") (proofroom-api super-dir conversations repos local-ok? request)
                (re-matches #"/api/vents(/.*)?" uri) (vents-api super-dir request)
                (str/starts-with? uri "/api/utkik/") (utkik-api utkik-dir request)
                (= uri "/api/docs") (if (= :get (:request-method request))
                                      (json-response 200 (docs/listing (doc-roots)))
                                      (json-response 405 {:error "Method not allowed"}))
                (= uri "/api/docs/state") (doc-state-api (doc-roots) request)
                (= uri "/api/docs/send") (doc-send-api (doc-roots) super-dir utkik-dir request)
                (= uri "/docs/view") (doc-page (doc-roots) request)
                (str/starts-with? uri "/api/jj/") (jj-api repos request)
                (str/starts-with? uri "/api/kaj/") (kaj-api request)
                (str/starts-with? uri "/api/biogate") (biogate-api request)
                (str/starts-with? uri "/api/machine") (machine-api request)
                (str/starts-with? uri "/api/heavy") (heavy-api request)
                (str/starts-with? uri "/api/") (api conversations super-dir request)
                :else (or (asset request) (json-response 404 {:error "Not found"}))))
         (catch Throwable e
           (binding [*out* *err*] (println "varv web:" uri (str e)))
           (json-response 500 {:error (str "Server error: " (or (ex-message e) (.getName (class e))))})))))))

(defn- remembered
  [f]
  (let [answer (atom nil)]
    (fn [] (or @answer (reset! answer (f))))))

(defn- counted
  [handler in-flight]
  (fn [request]
    (swap! in-flight inc)
    (try (handler request) (finally (swap! in-flight dec)))))

(defn- publish!
  [port]
  ;; tailscaled denies `tailscale serve` to non-root users; Guix root Shepherd
  ;; (`varv-web-serve`) owns the tailnet proxy on Linux. Only invoke directly
  ;; when running as root (uid 0).
  (let [{:keys [exit out]} (p/shell {:out :string :err :string :continue true} "id" "-u")]
    (when (and (zero? exit) (= "0" (str/trim out)))
      (let [{:keys [exit err]} (p/shell {:out :string :err :string :continue true}
                                        "tailscale" "serve" "--bg" (str "--https=" https-port)
                                        (str "http://127.0.0.1:" port))]
        (when-not (zero? exit)
          (binding [*out* *err*] (println "tailscale serve:" err)))))))

(defn serve!
  "Serve the site for the conversations under CONVERSATIONS, and the inbox of
  the controller in SUPER-DIR, on loopback PORT, published to the tailnet when
  PUBLISH?. OWNER, a function, names the tailnet user let in; it defaults to
  this node's owner. Returns {:stop :in-flight}, or nil when PORT is taken."
  [{:keys [conversations super-dir publish?] :as opts}]
  (let [in-flight (atom 0)
        at (or (:port opts) port)
        stop (try (server/run-server (counted (handler conversations (or (:owner opts) (remembered owner)) super-dir) in-flight)
                                     {:ip "127.0.0.1" :port at :max-body max-body})
                  (catch java.net.BindException _ nil))]
    (when stop
      (when publish? (publish! at))
      (future (try (assets/lookup "/") (docs/listing (docs/roots))
                   (catch Throwable e (binding [*out* *err*] (println "varv web: warming:" (str e))))))
      (let [unping (ping! super-dir)
            unwatch (watch-router! conversations super-dir)]
        {:stop (fn [& args] (unping) (unwatch) (apply stop args)) :in-flight in-flight}))))

(defn -main
  "Serve the site for the conversations under DATA-DIR on its own, for working
  on it. The controller serves it otherwise. Exits once the varv source changed
  and no request is being answered."
  [data-dir]
  (let [boot (version/fingerprint)
        {:keys [stop in-flight]} (or (serve! {:conversations (conversation/base)
                                              :super-dir (super/super-dir) :publish? true})
                                     (throw (ex-info (str "varv web: port " port " is taken") {})))]
    (version/record! data-dir "web" boot)
    (println "varv web on port" port)
    (version/follow! {:boot boot :idle? #(zero? @in-flight)
                      :exit! (fn [why]
                               (println "varv web: exiting because" why)
                               (stop :timeout 5000)
                               (System/exit 0))}))
  @(promise))
