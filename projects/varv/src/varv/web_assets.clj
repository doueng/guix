(ns varv.web-assets
  "What makes the phone's page quick to open (T253): the files under
  src/varv/web/ read once per process, each with its gzip and an ETag; an
  index.html that names them by content hash, so the phone keeps them for good,
  and carries the Scittle sources inline, so they need no request each; and
  responses compressed and answered 304 when the phone holds them already.
  The controller exits when the varv source changes, so nothing here outlives
  its files."
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io ByteArrayOutputStream]
           [java.security MessageDigest]
           [java.util Base64]
           [java.util.zip GZIPOutputStream]))

(def files
  "Each file the page loads, by its path, with its content type."
  {"/style.css" ["style.css" "text/css"]
   "/phone.css" ["phone.css" "text/css"]
   "/proofroom" ["proofroom.html" "text/html"]
   "/proofroom.css" ["proofroom.css" "text/css"]
   "/proofroom.js" ["proofroom.js" "text/javascript"]
   "/proofroom_safety.wasm" ["proofroom_safety.wasm" "application/wasm"]
   "/scittle.js" ["scittle.js" "text/javascript"]
   "/scittle.replicant.js" ["scittle.replicant.js" "text/javascript"]
   "/highlights.js" ["highlights.js" "text/javascript"]
   "/sw.js" ["sw.js" "text/javascript"]
   "/manifest.webmanifest" ["manifest.webmanifest" "application/manifest+json"]
   "/icon.svg" ["icon.svg" "image/svg+xml"]
   "/app.cljs" ["app.cljs" "text/plain"]
   "/jj.cljs" ["jj.cljs" "text/plain"]
   "/utkik.cljs" ["utkik.cljs" "text/plain"]
   "/utkik.cljc" ["utkik.cljc" "text/plain"]
   "/term.cljs" ["term.cljs" "text/plain"]
   "/termgrid.cljc" ["termgrid.cljc" "text/plain"]
   "/conversation.cljc" ["conversation.cljc" "text/plain"]
   "/markdown.cljc" ["markdown.cljc" "text/plain"]
   "/jetbrains-mono-regular.woff2" ["jetbrains-mono-regular.woff2" "font/woff2"]
   "/jetbrains-mono-bold.woff2" ["jetbrains-mono-bold.woff2" "font/woff2"]
   "/jetbrains-mono-italic.woff2" ["jetbrains-mono-italic.woff2" "font/woff2"]
   "/jetbrains-mono-bold-italic.woff2" ["jetbrains-mono-bold-italic.woff2" "font/woff2"]})

(def inlined
  "The Scittle sources index.html carries, in load order. Scittle fetches a
  src one after another, a round trip each. jj.cljs is not one: the page
  fetches it the first time the jj tab opens (T260)."
  ["conversation.cljc" "markdown.cljc" "utkik.cljc" "app.cljs"])

(defn- sha256 ^bytes [^bytes b]
  (.digest (MessageDigest/getInstance "SHA-256") b))

(defn- hex [^bytes b n]
  (subs (apply str (map #(format "%02x" %) b)) 0 n))

(defn gzip
  "The gzip of byte array B."
  ^bytes [^bytes b]
  (let [out (ByteArrayOutputStream.)]
    (with-open [z (GZIPOutputStream. out)]
      (.write z b))
    (.toByteArray out)))

(defn entry
  "BYTES served as CONTENT-TYPE: {:bytes :gzip :etag :type}."
  [^bytes bytes content-type]
  {:bytes bytes :gzip (gzip bytes) :etag (str "\"" (hex (sha256 bytes) 16) "\"") :type content-type})

(defn- resource-bytes [file]
  (with-open [in (io/input-stream (io/resource (str "varv/web/" file)))]
    (.readAllBytes in)))

(def boot-script
  "The inline script that paints the cached inbox before Scittle finishes
  loading, asks for the compact inbox immediately (matching the saved filter),
  and starts the service worker that keeps the shell for the next open."
  (str "try{"
       "var f=localStorage.getItem('inbox-filter')||'all';"
       "var q='compact=1&limit=60'+(f==='archived'?'&archived=1':'&archived=0');"
       "window.varvInbox=fetch('/api/super/threads?'+q).then(function(r){return r.text().then(function(t){return{ok:r.ok,status:r.status,statusText:r.statusText,text:t};});});"
       "if(!location.hash||location.hash==='#inbox'){"
       "var raw=localStorage.getItem('varv-inbox');"
       "if(raw){var d=JSON.parse(raw),app=document.getElementById('app');"
       "if(d&&d.sections&&app&&(location.hash||!(d.router&&d.router.enabled===false))){"
       "var g={'on-you':'●','working':'◐','stuck':'✖','done':'✓','archived':'▪','quiet':'·'};"
       "var esc=function(s){return String(s==null?'':s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/\"/g,'&quot;');};"
       "var h='<div class=\"frame docked\"><div class=\"app\"><section class=\"list\"><header class=\"lh\"><h1>varv</h1><span class=\"live off\">syncing</span></header>';"
       "var ny=(d['needs-you']||[]);"
       "if((f==='all'||f==='you')&&ny.length){h+='<div class=\"needs-you\">';for(var i=0;i<ny.length&&i<20;i++){var it=ny[i];if(it.kind!=='followup')h+='<a class=\"row\" href=\"#'+esc(it.thread)+'\"><span class=\"g on-you\">●</span><span class=\"id\">'+esc(it.thread)+'</span><span class=\"t\">'+esc(it.text)+'</span></a>';}h+='</div>';}"
       "var secs=d.sections||[],n=0;"
       "for(var si=0;si<secs.length&&n<30;si++){var s=secs[si];if(f==='archived'?s.section!=='archived':(s.section==='archived'||s.section==='stopped'||s.section==='waiting'||s.section==='followups'))continue;var ts=s.threads||[];for(var ti=0;ti<ts.length&&n<30;ti++,n++){var t=ts[ti];h+='<a class=\"row'+(t.unread?' unread':'')+'\" href=\"#'+esc(t.id)+'\"><span class=\"g '+esc(t.status)+'\">'+(g[t.status]||'·')+'</span><span class=\"id\">'+esc(t.id)+'</span><span class=\"t\">'+esc(t.title)+'</span></a>';}}"
       "h+='</section></div></div>';app.innerHTML=h;}"
       "}"
       "}"
       "}catch(e){window.varvInbox=window.varvInbox||fetch('/api/super/threads?compact=1&limit=60&archived=0').then(function(r){return r.text().then(function(t){return{ok:r.ok,status:r.status,statusText:r.statusText,text:t};});});}"
       "if('serviceWorker'in navigator)navigator.serviceWorker.register('/sw.js').catch(function(){});"))

(defn script-hash
  "The CSP source that lets the inline script TEXT run."
  [text]
  (str "'sha256-" (.encodeToString (Base64/getEncoder) (sha256 (.getBytes ^String text "UTF-8"))) "'"))

(defn- index-html
  [etags]
  (let [html (String. ^bytes (resource-bytes "index.html") "UTF-8")
        versioned (fn [path] (str path "?v=" (str/replace (etags path) "\"" "")))
        inline (str/join "\n  " (for [f inlined]
                                   (str "<script type=\"application/x-scittle\" data-src=\"/" f "\">\n"
                                        (String. ^bytes (resource-bytes f) "UTF-8") "</script>")))]
    (-> html
        (str/replace #"(href|src)=\"(/[^\"?]+\.(?:css|js|cljs|cljc|svg|webmanifest))\"" (fn [[_ attr path]] (str attr "=\"" (versioned path) "\"")))
        (str/replace "<!-- boot -->" (str "<script>" boot-script "</script>"))
        (str/replace #"(?s)<!-- scittle -->.*<!-- /scittle -->" (str/re-quote-replacement inline)))))

(defn- versioned-html
  [file etags]
  (let [html (String. ^bytes (resource-bytes file) "UTF-8")
        versioned (fn [path] (if-let [tag (etags path)]
                               (str path "?v=" (str/replace tag "\"" ""))
                               path))]
    (str/replace html #"(href|src)=\"(/[^\"?]+\.(?:css|js|cljs|cljc|svg|webmanifest))\""
                 (fn [[_ attr path]] (str attr "=\"" (versioned path) "\"")))))

(defn- build []
  (let [by-path (into {} (for [[path [file type]] files] [path (entry (resource-bytes file) type)]))
        etags (into {} (for [[path e] by-path] [path (:etag e)]))
        legacy-index (index-html etags)
        proofroom (versioned-html "proofroom.html" etags)
        proofroom-entry (entry (.getBytes ^String proofroom "UTF-8") "text/html")
        legacy-entry (entry (.getBytes ^String legacy-index "UTF-8") "text/html")]
    (assoc by-path
           "/" proofroom-entry
           "/proofroom" proofroom-entry
           "/ops" legacy-entry)))

(def ^:private built (delay (build)))

(defn lookup
  "The asset at URI, or nil."
  [uri]
  (get @built uri))

(defn accepts-gzip? [{:keys [headers]}]
  (boolean (re-find #"\bgzip\b" (str (get headers "accept-encoding")))))

(defn not-modified? [{:keys [headers]} etag]
  (when-let [held (get headers "if-none-match")]
    (some #{etag "*"} (map str/trim (str/split held #",")))))

(defn- content-type
  [type]
  (if (str/starts-with? type "text/") (str type "; charset=utf-8") type))

(defn respond
  "The response to REQUEST with ENTRY: 304 when the phone holds it, else the
  bytes, gzipped when it accepts that. HEADERS are added either way."
  [request {:keys [bytes etag type] :as entry} headers]
  (let [headers (merge {"ETag" etag "Vary" "Accept-Encoding"} headers)]
    (cond (not-modified? request etag) {:status 304 :headers headers}
          (and (accepts-gzip? request) (< (alength ^bytes (:gzip entry)) (alength ^bytes bytes)))
          {:status 200 :headers (assoc headers "Content-Type" (content-type type) "Content-Encoding" "gzip")
           :body (java.io.ByteArrayInputStream. (:gzip entry))}
          :else {:status 200 :headers (assoc headers "Content-Type" (content-type type))
                 :body (java.io.ByteArrayInputStream. bytes)})))

(def ^:private min-gzip
  "Below about a packet, gzip saves nothing worth its time."
  1400)

(defn compress
  "RESPONSE to REQUEST with a string body given an ETag, answered 304 when
  the phone holds it, and gzipped when it is large and the phone accepts that.
  Any other response (or one that already carries an ETag) is left as it is."
  [request {:keys [status body headers] :as response}]
  (if-not (and (= 200 status) (string? body) (not (get headers "Content-Encoding")) (not (get headers "ETag")))
    response
    (let [bytes (.getBytes ^String body "UTF-8")
          etag (str "\"" (hex (sha256 bytes) 16) "\"")
          headers (assoc headers "ETag" etag "Vary" "Accept-Encoding")]
      (cond (not-modified? request etag) {:status 304 :headers headers}
            (and (accepts-gzip? request) (>= (alength bytes) min-gzip))
            {:status 200 :headers (assoc headers "Content-Encoding" "gzip") :body (java.io.ByteArrayInputStream. (gzip bytes))}
            :else (assoc response :headers headers)))))