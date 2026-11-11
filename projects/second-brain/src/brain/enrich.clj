(ns brain.enrich
  "Fetch each saved page once and keep its readable text locally, so search
  covers what the page says and a dead link is known to be dead.
  Fetched text is data: it is stored and searched, never obeyed."
  (:require [babashka.http-client :as http]
            [brain.db :as db]
            [brain.html :as html]
            [brain.url :as url]
            [clojure.string :as str])
  (:import (java.net InetAddress)))

(def max-bytes (* 2 1024 1024))
(def max-text 200000)
(def ^:dynamic *allow-private* false)

;; --- extraction

(defn- strip-blocks [page]
  (-> page
      (str/replace #"(?is)<!--.*?-->" " ")
      (str/replace #"(?is)<(script|style|noscript|svg|template|iframe|nav|header|footer|aside|form)\b.*?</\1\s*>" " ")))

(defn- innermost
  "The longest element named TAG in PAGE, or nil."
  [page tag]
  (->> (re-seq (re-pattern (str "(?is)<" tag "\\b[^>]*>(.*?)</" tag "\\s*>")) page)
       (map second) (sort-by count >) first))

(defn- text-of [fragment]
  (-> fragment
      (str/replace #"(?i)<(br|/p|/div|/li|/h[1-6]|/tr|/blockquote|/pre)\b[^>]*>" "\n")
      (str/replace #"(?s)<[^>]*>" " ")
      html/unescape
      (str/replace "&nbsp;" " ")
      (str/replace #"[ \t\x0B\f\r\u00a0]+" " ")
      (str/replace #" ?\n ?" "\n")
      (str/replace #"\n{3,}" "\n\n")
      str/trim))

(defn- meta-content [page k]
  (some->> (re-seq #"(?is)<meta\s[^>]*>" page)
           (filter #(re-find (re-pattern (str "(?i)(name|property)\\s*=\\s*[\"']" k "[\"']")) %))
           first
           (re-find #"(?is)content\s*=\s*(?:\"([^\"]*)\"|'([^']*)')")
           rest (some identity) html/unescape str/trim not-empty))

(defn extract
  "The title, description and readable text of an HTML page."
  [page]
  (let [clean (strip-blocks page)
        main (or (innermost clean "article") (innermost clean "main") (innermost clean "body") clean)
        text (text-of main)]
    {:title (or (meta-content page "og:title")
                (some-> (re-find #"(?is)<title[^>]*>(.*?)</title>" page) second text-of not-empty))
     :description (or (meta-content page "description") (meta-content page "og:description"))
     :body (not-empty (subs text 0 (min max-text (count text))))}))

;; --- fetching

(defn private-host?
  "True when HOST resolves inside this machine or its private networks, which
  a saved link must never make the fetcher visit."
  [host]
  (try
    (boolean
     (or (re-find #"(?i)(^localhost$|\.local$|\.ts\.net$|\.internal$)" host)
         (some (fn [^InetAddress a]
                 (let [[b0 b1] (map #(bit-and % 0xff) (.getAddress a))]
                   (or (.isLoopbackAddress a) (.isSiteLocalAddress a) (.isLinkLocalAddress a)
                       (.isAnyLocalAddress a) (.isMulticastAddress a)
                       (and (= b0 100) (<= 64 b1 127))        ; carrier NAT, tailscale
                       (and (= 16 (count (.getAddress a))) (= 0xfc (bit-and b0 0xfe))))))
               (InetAddress/getAllByName host))))
    (catch java.net.UnknownHostException _ false)))

(defn- read-capped [stream]
  (with-open [in stream]
    (let [buf (byte-array max-bytes)]
      (loop [n 0]
        (let [r (.read in buf n (- max-bytes n))]
          (if (or (neg? r) (= (+ n r) max-bytes))
            (java.util.Arrays/copyOf buf (max 0 (+ n (max r 0))))
            (recur (+ n r))))))))

(defn- charset [content-type bytes]
  (let [head (String. bytes 0 (min 2048 (count bytes)) "ISO-8859-1")
        named (or (second (re-find #"(?i)charset=\"?([\w-]+)" (str content-type)))
                  (second (re-find #"(?i)<meta[^>]+charset=[\"']?([\w-]+)" head)))]
    (try (java.nio.charset.Charset/forName named) (catch Exception _ java.nio.charset.StandardCharsets/UTF_8))))

(def ^:private client (delay (http/client {:follow-redirects :never :connect-timeout 10000})))
(def max-hops 5)

(defn- allowed? [link]
  (when-let [host (url/raw-host link)]
    (or *allow-private* (not (private-host? host)))))

(defn- get-following
  "GET LINK, following up to max-hops redirects and checking each address on
  the way, so a public page cannot send the fetcher inside. Returns the last
  response, or :refused."
  [link]
  (loop [link link hops 0]
    (if-not (allowed? link)
      :refused
      (let [r (http/get link {:client @client :as :stream :throw false :timeout 20000
                              :headers {"User-Agent" "Mozilla/5.0 (X11; Linux) second-brain/1 (personal bookmark archiver)"
                                        "Accept" "text/html,application/xhtml+xml;q=0.9,*/*;q=0.5"}})
            location (get-in r [:headers "location"])]
        (if (and (#{301 302 303 307 308} (:status r)) location (< hops max-hops))
          (do (.close (:body r))
              (recur (str (.resolve (java.net.URI. link) (str/replace location " " "%20"))) (inc hops)))
          r)))))

(defn fetch
  "Fetch URL and return {:status ok|dead|skipped|error ...} with :title
  :description :body when the page is HTML."
  [link]
  (if-not (allowed? link)
    {:status "skipped"}
      (try
        (let [r (get-following link)
              ctype (when (map? r) (get-in r [:headers "content-type"]))]
          (cond
            (= :refused r) {:status "skipped"}
            (#{404 410} (:status r)) (do (.close (:body r)) {:status "dead"})
            (not (<= 200 (:status r) 299)) (do (.close (:body r)) {:status (str "error " (:status r))})
            (not (re-find #"(?i)html|text/plain" (str ctype))) (do (.close (:body r)) {:status "skipped"})
            :else (let [bytes (read-capped (:body r))
                        page (String. bytes (charset ctype bytes))]
                    (assoc (if (re-find #"(?i)text/plain" (str ctype))
                             {:body (not-empty (subs page 0 (min max-text (count page))))}
                             (extract page))
                           :status "ok"))))
        (catch java.net.UnknownHostException _ {:status "dead"})
        (catch java.net.ConnectException _ {:status "dead"})
        (catch Exception e
          (if (instance? java.net.UnknownHostException (ex-cause e))
            {:status "dead"}
            {:status (str "error " (.getSimpleName (class e)))})))))

;; --- applying

(defn result-sql [id {:keys [status title description body]}]
  (str "UPDATE items SET fetch_status = " (db/lit status)
       ", fetched_at = " (quot (System/currentTimeMillis) 1000)
       ", title = coalesce(nullif(title, ''), " (db/lit title) ")"
       ", description = coalesce(" (db/lit description) ", description)"
       ", body = coalesce(" (db/lit body) ", body)"
       " WHERE id = " id ";\n"))

(defn pending
  "Up to LIMIT items never fetched. Posts on X need a login to read and
  already carry their text, so they are left alone."
  [limit]
  (db/query (str "SELECT id, url, site FROM items WHERE fetched_at IS NULL AND coalesce(site, '') <> 'x.com'"
                 " ORDER BY id LIMIT " limit)))

(defn enrich!
  "Fetch pending items, one host at a time per worker with DELAY-MS between
  its requests, and return a count per outcome."
  [{:keys [limit workers delay-ms] :or {limit 100000 workers 4 delay-ms 500}}]
  (db/init!)
  (let [lock (Object.)
        lanes (vals (group-by #(mod (hash (:site %)) workers) (pending limit)))
        run (fn [lane]
              (doall (for [{:keys [id url]} lane]
                       (let [r (fetch url)]
                         (locking lock (db/exec! (result-sql id r)))
                         (Thread/sleep delay-ms)
                         (first (str/split (:status r) #" "))))))
        outcomes (frequencies (mapcat deref (mapv #(future (run %)) lanes)))]
    (db/reindex!)
    outcomes))

(defn main [& _]
  (let [args (apply hash-map *command-line-args*)]
    (prn (enrich! (cond-> {}
                    (args "--limit") (assoc :limit (parse-long (args "--limit"))))))
    (shutdown-agents)))
