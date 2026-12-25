(ns r2-s3
  "Minimal AWS SigV4 S3 client and Guix substitute uploader for Cloudflare R2.
  Zero external dependencies: uses snabb's built-in babashka.http-client and JCA
  SHA-256 / HmacSHA256. No-ops cleanly until /var/lib/prebuild/r2.edn exists."
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.net URI)
           (java.security MessageDigest)
           (java.time Instant ZoneOffset)
           (java.time.format DateTimeFormatter)
           (javax.crypto Mac)
           (javax.crypto.spec SecretKeySpec)))

(def default-config-path "/var/lib/prebuild/r2.edn")

(def ^:private amz-date-fmt
  (.withZone (DateTimeFormatter/ofPattern "yyyyMMdd'T'HHmmss'Z'") ZoneOffset/UTC))

(def ^:private date-stamp-fmt
  (.withZone (DateTimeFormatter/ofPattern "yyyyMMdd") ZoneOffset/UTC))

(defn hex-bytes [^bytes bs]
  (let [sb (StringBuilder. (* 2 (alength bs)))]
    (dotimes [i (alength bs)]
      (.append sb (format "%02x" (bit-and (aget bs i) 0xff))))
    (str sb)))

(defn sha256-bytes [^bytes bs]
  (let [md (MessageDigest/getInstance "SHA-256")]
    (.update md bs)
    (hex-bytes (.digest md))))

(defn sha256-str [^String s]
  (sha256-bytes (.getBytes s "UTF-8")))

(defn sha256-file [path]
  (let [md (MessageDigest/getInstance "SHA-256")
        buf (byte-array 65536)]
    (with-open [in (io/input-stream (io/file (str path)))]
      (loop []
        (let [n (.read in buf)]
          (when (pos? n)
            (.update md buf 0 n)
            (recur)))))
    (hex-bytes (.digest md))))

(defn hmac-sha256 [^bytes key-bytes ^String data]
  (let [mac (Mac/getInstance "HmacSHA256")]
    (.init mac (SecretKeySpec. key-bytes "HmacSHA256"))
    (.doFinal mac (.getBytes data "UTF-8"))))

(defn- unreserved-byte? [b]
  (let [c (bit-and b 0xff)]
    (or (<= (int \A) c (int \Z))
        (<= (int \a) c (int \z))
        (<= (int \0) c (int \9))
        (= c (int \-)) (= c (int \_)) (= c (int \.)) (= c (int \~)))))

(defn uri-encode-segment [^String s]
  (let [bs (.getBytes s "UTF-8")
        sb (StringBuilder.)]
    (dotimes [i (alength bs)]
      (let [b (aget bs i)]
        (if (unreserved-byte? b)
          (.append sb (char (bit-and b 0xff)))
          (.append sb (format "%%%02X" (bit-and b 0xff))))))
    (str sb)))

(defn canonical-uri
  "Path-style S3 canonical URI for BUCKET and KEY."
  [bucket key]
  (let [clean-key (str/replace (str key) #"^/+" "")
        segs (cons bucket (remove str/blank? (str/split clean-key #"/")))]
    (str "/" (str/join "/" (map uri-encode-segment segs)))))

(defn host-header [^URI uri]
  (let [h (.getHost uri)
        p (.getPort uri)
        scheme (.getScheme uri)]
    (if (or (neg? p)
            (and (= "https" scheme) (= 443 p))
            (and (= "http" scheme) (= 80 p)))
      h
      (str h ":" p))))

(defn sign-request
  "Compute AWS Signature Version 4 headers for an S3/R2 request.
  Returns {:url str :headers {..}}."
  [{:keys [endpoint bucket access-key-id secret-access-key region]
    :or {region "auto"}}
   {:keys [method key payload-sha256 content-type instant]
    :or {instant (Instant/now)}}]
  (let [base (str/replace (str endpoint) #"/+$" "")
        uri (URI. base)
        host (host-header uri)
        c-uri (canonical-uri bucket key)
        method-up (str/upper-case (name method))
        amz-date (.format amz-date-fmt instant)
        date-stamp (.format date-stamp-fmt instant)
        p-hash (or payload-sha256 (sha256-str ""))
        signed-map (cond-> {"host" host
                            "x-amz-content-sha256" p-hash
                            "x-amz-date" amz-date}
                     content-type (assoc "content-type" content-type))
        sorted-keys (sort (keys signed-map))
        c-headers (apply str (map (fn [k] (str k ":" (str/trim (get signed-map k)) "\n")) sorted-keys))
        signed-headers (str/join ";" sorted-keys)
        c-request (str method-up "\n"
                       c-uri "\n"
                       "\n"
                       c-headers "\n"
                       signed-headers "\n"
                       p-hash)
        scope (str date-stamp "/" region "/s3/aws4_request")
        string-to-sign (str "AWS4-HMAC-SHA256\n"
                            amz-date "\n"
                            scope "\n"
                            (sha256-str c-request))
        k-date (hmac-sha256 (.getBytes (str "AWS4" secret-access-key) "UTF-8") date-stamp)
        k-region (hmac-sha256 k-date region)
        k-service (hmac-sha256 k-region "s3")
        k-signing (hmac-sha256 k-service "aws4_request")
        signature (hex-bytes (hmac-sha256 k-signing string-to-sign))
        auth (str "AWS4-HMAC-SHA256 Credential=" access-key-id "/" scope
                  ", SignedHeaders=" signed-headers
                  ", Signature=" signature)
        out-headers (cond-> {"x-amz-content-sha256" p-hash
                             "x-amz-date" amz-date
                             "authorization" auth}
                      content-type (assoc "content-type" content-type))]
    {:url (str base c-uri)
     :headers out-headers
     :canonical-request c-request
     :string-to-sign string-to-sign
     :signature signature}))

(defn load-config
  "Load R2 S3 credentials EDN from PATH (or PREBUILD_R2_CONFIG / default-config-path).
  Returns nil when the file does not exist or is incomplete."
  ([] (load-config (or (not-empty (System/getenv "PREBUILD_R2_CONFIG")) default-config-path)))
  ([path]
   (when (and path (fs/exists? path))
     (let [cfg (edn/read-string (slurp (str path)))]
       (when (every? #(not (str/blank? (str (get cfg %))))
                     [:endpoint :bucket :access-key-id :secret-access-key])
         cfg)))))

(defn narinfo->nar-path
  "Extract the relative URL path (e.g. `nar/zstd/<hash>-<name>`) from a narinfo body."
  [narinfo-text]
  (when (string? narinfo-text)
    (some-> (second (re-find #"(?m)^URL:\s*(\S+)\s*$" narinfo-text))
            (str/replace #"^/+" ""))))

(defn head-object [cfg key]
  (let [{:keys [url headers]} (sign-request cfg {:method :head :key key})
        {:keys [status]} (http/head url {:headers headers :timeout 15000 :throw false})]
    (= 200 status)))

(defn put-bytes! [cfg key ^bytes body content-type]
  (let [p-hash (sha256-bytes body)
        {:keys [url headers]} (sign-request cfg {:method :put :key key
                                                 :payload-sha256 p-hash
                                                 :content-type content-type})
        {:keys [status body]} (http/put url {:headers headers :body body :timeout 60000 :throw false})]
    (when-not (<= 200 status 299)
      (throw (ex-info (str "R2 PUT " key " failed: HTTP " status " " body) {:status status :key key})))))

(defn put-file! [cfg key path content-type]
  (let [p-hash (sha256-file path)
        {:keys [url headers]} (sign-request cfg {:method :put :key key
                                                 :payload-sha256 p-hash
                                                 :content-type content-type})
        {:keys [status body]} (http/put url {:headers headers :body (io/file (str path))
                                             :timeout 300000 :throw false})]
    (when-not (<= 200 status 299)
      (throw (ex-info (str "R2 PUT " key " failed: HTTP " status " " body) {:status status :key key})))))

(defn- download-to-file! [url dest]
  (let [{:keys [status body]} (http/get url {:as :stream :timeout 300000 :throw false})]
    (when-not (= 200 status)
      (throw (ex-info (str "GET " url " failed: HTTP " status) {:status status :url url})))
    (with-open [in body
                out (io/output-stream (io/file (str dest)))]
      (io/copy in out))))

(defn ensure-nix-cache-info! [cfg publish-url]
  (when-not (head-object cfg "nix-cache-info")
    (let [{:keys [status body]} (http/get (str publish-url "/nix-cache-info")
                                          {:timeout 15000 :throw false})]
      (when (= 200 status)
        (put-bytes! cfg "nix-cache-info" (.getBytes ^String body "UTF-8")
                    "text/x-nix-cache-info; charset=utf-8")))))

(defn sync-one!
  "Mirror one store item from local guix-publish to R2.
  Uploads the NAR before its .narinfo so a .narinfo never dangles."
  [cfg publish-url item]
  (let [base (str (fs/file-name item))]
    (when (>= (count base) 32)
      (let [hash32 (subs base 0 32)
            narinfo-key (str hash32 ".narinfo")]
        (if (head-object cfg narinfo-key)
          :skipped
          (let [{:keys [status body]} (http/get (str publish-url "/" narinfo-key)
                                                {:timeout 30000 :throw false})]
            (when-not (= 200 status)
              (throw (ex-info (str "local publish " narinfo-key " returned HTTP " status) {:status status})))
            (let [nar-path (narinfo->nar-path body)]
              (when (str/blank? nar-path)
                (throw (ex-info (str "missing URL line in " narinfo-key) {:key narinfo-key})))
              (when-not (head-object cfg nar-path)
                (let [tmp (fs/create-temp-file {:prefix "r2-nar-" :suffix ".nar"})]
                  (try
                    (download-to-file! (str publish-url "/" nar-path) tmp)
                    (put-file! cfg nar-path tmp "application/octet-stream")
                    (finally (fs/delete-if-exists tmp)))))
              (put-bytes! cfg narinfo-key (.getBytes ^String body "UTF-8")
                          "application/x-nix-narinfo; charset=utf-8")
              :uploaded)))))))

(defn sync-store-items!
  "Mirror ITEMS to Cloudflare R2 if configured. Never throws on missing config;
  logs per-item errors so R2 hiccups never break local prebuilds."
  ([items] (sync-store-items! (load-config) "http://localhost:8080" items))
  ([cfg publish-url items]
   (if-not cfg
     {:enabled? false :uploaded 0 :skipped 0 :failed 0}
     (let [items (vec (remove str/blank? (distinct items)))
           counts (atom {:enabled? true :uploaded 0 :skipped 0 :failed 0})]
       (when (seq items)
         (try
           (ensure-nix-cache-info! cfg publish-url)
           (catch Exception e
             (binding [*out* *err*]
               (println "r2-s3: nix-cache-info warning:" (ex-message e)))))
         (println "mirroring" (count items) "store item(s) to R2 bucket" (:bucket cfg))
         (doseq [batch (partition-all 4 items)]
           (doall
            (pmap (fn [item]
                    (try
                      (case (sync-one! cfg publish-url item)
                        :uploaded (swap! counts update :uploaded inc)
                        :skipped (swap! counts update :skipped inc)
                        nil)
                      (catch Exception e
                        (swap! counts update :failed inc)
                        (binding [*out* *err*]
                          (println "r2-s3: failed" item ":" (ex-message e))))))
                  batch))))
       @counts))))
