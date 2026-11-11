(ns brain.url
  "URL normalization: the key two saves must share to count as one item."
  (:require [clojure.string :as str]))

(def tracking-params
  #{"fbclid" "gclid" "dclid" "msclkid" "igshid" "mc_cid" "mc_eid" "ref_src"
    "ref_url" "_hsenc" "_hsmi" "yclid" "spm"})

(defn- tracking? [host k]
  (or (str/starts-with? k "utm_")
      (tracking-params k)
      ;; x.com share links carry ?s=20&t=...
      (and (= host "x.com") (#{"s" "t" "lang"} k))))

(defn- canon-host [host]
  (let [h (-> (str/lower-case host)
              (str/replace #"^[^@]*@" "")
              (str/replace #":(80|443)$" "")
              (str/replace #"\.$" "")
              (str/replace #"^(www|m|mobile)\.(?=[^.]+\.)" ""))]
    (case h
      ("twitter.com" "nitter.net") "x.com"
      ("old.reddit.com" "new.reddit.com" "np.reddit.com") "reddit.com"
      "music.youtube.com" "youtube.com"
      h)))

(defn- parse-query [q]
  (when (seq q)
    (for [kv (str/split q #"&") :when (seq kv)
          :let [[k v] (str/split kv #"=" 2)]]
      [k v])))

(defn parse
  "Split an http(s) URL into {:host :path :query :fragment}, or nil for
  anything else (javascript:, chrome:, file:, mailto:)."
  [url]
  (when-let [[_ host path query frag]
             (re-matches #"(?i)https?://([^/?#]+)([^?#]*)(?:\?([^#]*))?(?:#(.*))?" (str/trim (str url)))]
    {:host (canon-host host) :path path :query (parse-query query) :fragment frag}))

(defn normalize
  "The dedupe key for URL, or nil when it is not a web page."
  [url]
  (when-let [{:keys [host path query fragment]} (parse url)]
    (let [[host path query]
          (cond
            (and (= host "youtu.be") (re-matches #"/[\w-]+/?" path))
            ["youtube.com" "/watch" (cons ["v" (second (re-matches #"/([\w-]+)/?" path))]
                                          (filter #(= "list" (first %)) query))]
            (and (= host "youtube.com") (= path "/watch"))
            [host path (filter #(#{"v" "list"} (first %)) query)]
            ;; One post has many addresses: /user/status/ID, /i/web/status/ID, /ID/photo/1.
            (and (= host "x.com") (re-find #"/status(?:es)?/\d+" path))
            [host (str "/i/status/" (second (re-find #"/status(?:es)?/(\d+)" path))) nil]
            :else [host path query])
          path (str/replace path #"/+$" "")
          query (->> query (remove #(tracking? host (first %))) (sort-by (juxt first (comp str second))))
          ;; Keep only fragments that route a single-page app.
          fragment (when (and fragment (re-find #"^[!/]" fragment)) fragment)]
      (str "https://" host path
           (when (seq query)
             (str "?" (str/join "&" (map (fn [[k v]] (if v (str k "=" v) k)) query))))
           (when fragment (str "#" fragment))))))

(defn raw-host
  "The host exactly as URL names it, lower-cased and without port or login:
  the name a client would resolve."
  [url]
  (some-> (re-matches #"(?i)https?://([^/?#]+).*" (str/trim (str url))) second
          (str/replace #"^[^@]*@" "") (str/replace #":\d+$" "") str/lower-case))

(defn site
  "The host to show and filter by."
  [url]
  (:host (parse url)))

(defn kind
  "A coarse type from the URL alone."
  [url]
  (let [{:keys [host path]} (parse url)]
    (cond
      (nil? host) "page"
      (and (= host "x.com") (re-find #"/status/\d+" path)) "post"
      (#{"youtube.com" "vimeo.com"} host) "video"
      (and (#{"github.com" "gitlab.com" "codeberg.org"} host)
           (re-matches #"/[^/]+/[^/]+/?" path)) "repo"
      (or (and (= host "news.ycombinator.com") (= path "/item"))
          (and (= host "reddit.com") (re-find #"/comments/" path))
          (#{"stackoverflow.com" "lobste.rs"} host)) "thread"
      (str/ends-with? (str/lower-case path) ".pdf") "pdf"
      :else "page")))
