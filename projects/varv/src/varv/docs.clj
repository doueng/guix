(ns varv.docs
  "The HTML explainers and interactive widgets the phone can read: .html files
  that carry <meta name=\"varv-doc\" content=\"T12\"> (or bbh-doc, its old name)
  under the doc roots. A root is a directory, searched for **.html, or
  [directory glob]. Only a file this finds is ever served, so the roots are the
  allowlist.

  Also provides versioned, atomic, 1 MiB-capped JSON state per doc path so a
  sandboxed HTML widget and a varv agent share live state cleanly."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [varv.super.client :as client]
            [varv.sysenv :as sysenv]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.security MessageDigest]))

(defn- expand [dir]
  (str (fs/expand-home dir)))

(defn default-roots
  "Scratch explainers in /tmp and those Workers leave in wf evidence."
  []
  [["/tmp" "*.html"]
   [(str (fs/path (sysenv/app-dir (or (sysenv/getenv "XDG_STATE_HOME") (expand "~/.local/state"))) "workflows"))
    "*/evidence/**.html"]])

(defn roots
  "The doc roots: policy.edn :docs, else `default-roots`."
  []
  (let [f (client/policy-file)
        docs (when (fs/exists? f) (:docs (try (edn/read-string (slurp (str f))) (catch Exception _ nil))))]
    (or docs (default-roots))))

(def max-state-bytes
  "Maximum serialized JSON size for one doc's shared state (1 MiB)."
  (* 1024 1024))

(defn default-state-dir
  "Directory holding per-doc shared JSON state files."
  []
  (str (fs/path (sysenv/app-dir (or (sysenv/getenv "XDG_STATE_HOME") (expand "~/.local/state"))) "doc-state")))

(defn- path-key [path]
  (let [canon (str (try (fs/real-path path) (catch Exception _ (fs/normalize (fs/absolutize path)))))
        digest (.digest (MessageDigest/getInstance "SHA-256") (.getBytes canon "UTF-8"))]
    (apply str (map #(format "%02x" %) digest))))

(defn state-file
  "Path to the JSON state file for doc PATH under STATE-DIR."
  [state-dir path]
  (str (fs/path state-dir (str (path-key path) ".json"))))

(def ^:private state-lock (Object.))

(defn read-state
  "Read the shared JSON state for doc PATH under STATE-DIR.
  Returns {:path PATH :version N :state <value> :updated-at <iso-or-nil>}."
  [state-dir path]
  (let [f (state-file state-dir path)]
    (or (when (fs/regular-file? f)
          (try
            (let [m (json/parse-string (slurp f) true)]
              {:path path
               :version (long (or (:version m) 0))
               :state (:state m)
               :updated-at (:updated-at m)})
            (catch Exception _ nil)))
        {:path path :version 0 :state nil :updated-at nil})))

(defn write-state!
  "Persist NEXT-STATE for doc PATH under STATE-DIR with 1 MiB JSON cap and
  optional optimistic concurrency (:expected-version). Writes atomically."
  ([state-dir path next-state] (write-state! state-dir path next-state nil))
  ([state-dir path next-state {:keys [expected-version]}]
   (let [payload-bytes (count (.getBytes ^String (json/generate-string next-state) "UTF-8"))]
     (when (> payload-bytes max-state-bytes)
       (throw (ex-info (str "Doc state exceeds " max-state-bytes " bytes (" payload-bytes ")")
                       {:error :too-large :bytes payload-bytes :limit max-state-bytes})))
     (locking state-lock
       (let [cur (read-state state-dir path)]
         (when (and (some? expected-version) (not= (long expected-version) (:version cur)))
           (throw (ex-info "Doc state version conflict"
                           {:error :conflict :current cur})))
         (let [nxt {:path path
                    :version (inc (:version cur))
                    :state next-state
                    :updated-at (str (java.time.Instant/now))}
               f (state-file state-dir path)
               tmp (str f ".tmp-" (System/nanoTime))]
           (fs/create-dirs state-dir)
           (spit tmp (json/generate-string nxt))
           (fs/move tmp f {:atomic-move true :replace-existing true})
           nxt))))))

(defn state
  "Read the shared JSON state for doc PATH from the default state dir."
  [path]
  (read-state (default-state-dir) path))

(defn set-state!
  "Write NEXT-STATE for doc PATH to the default state dir (1 MiB JSON cap)."
  ([path next-state] (write-state! (default-state-dir) path next-state nil))
  ([path next-state opts] (write-state! (default-state-dir) path next-state opts)))

(defn- text
  [s]
  (when s
    (let [t (-> s
                (str/replace #"<[^>]*>" " ")
                (str/replace #"&#(\d+);" #(str (char (parse-long (second %)))))
                (str/replace #"&(amp|lt|gt|quot|apos|middot|nbsp|mdash|ndash|rarr);"
                             #(case (second %) "amp" "&" "lt" "<" "gt" ">" "quot" "\"" "apos" "'"
                                    "middot" "·" "nbsp" " " "mdash" "—" "ndash" "–" "rarr" "→"))
                (str/replace #"\s+" " ")
                str/trim)]
      (when-not (str/blank? t) t))))

(defn- metas
  [html]
  (into {} (for [tag (re-seq #"(?is)<meta\s[^>]*>" html)
                 :let [attr (fn [k] (some->> (re-find (re-pattern (str "(?is)\\s" k "\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')")) tag) rest (some identity)))
                       n (attr "name")]
                 :when n]
             [(str/lower-case n) (str (attr "content"))])))

(defn read-doc
  "The listing entry for the HTML text of file PATH, or nil when it is not
  tagged as a doc."
  [path html]
  (let [m (metas html)]
    (when-let [tag (or (m "varv-doc") (m "bbh-doc"))]
      (let [title (or (text (second (re-find #"(?is)<title[^>]*>(.*?)</title>" html)))
                      (str (fs/file-name path)))
            heading (some #(let [t (text %)] (when (and t (not= t title)) t))
                          (map second (re-seq #"(?is)<h[12][^>]*>(.*?)</h[12]>" html)))
            kind (not-empty (str/trim (str (m "doc-kind"))))
            status (not-empty (str/trim (str (m "doc-status"))))]
        (cond-> {:path path
                 :title title
                 :description (or (text (m "description")) heading "")
                 :thread (re-find #"T\d+" tag)
                 :temporary (str/starts-with? path "/tmp/")}
          kind (assoc :kind kind)
          status (assoc :status status))))))

(def head-bytes
  "How much of a file the listing reads. Its title, metas and first heading sit
  near the top, and a whole recording or gallery page can be far larger than
  the server's heap."
  (* 256 1024))

(defn- head
  [path]
  (with-open [in (java.io.FileInputStream. (str path))]
    (String. (.readNBytes in (int head-bytes)) "UTF-8")))

(def ^:private cache
  "Each file's entry by path, current while its modified time is."
  (atom {}))

(defn- entry [path]
  (let [modified (fs/file-time->millis (fs/last-modified-time path))
        held (get @cache path)]
    (if (= modified (:modified held))
      (:doc held)
      (let [doc (some-> (try (read-doc path (head path)) (catch Throwable _ nil))
                        (assoc :modified (str (java.time.Instant/ofEpochMilli modified))))]
        (swap! cache assoc path {:modified modified :doc doc})
        doc))))

(defn- under? [dir path]
  (str/starts-with? path (str dir "/")))

(defn listing
  "The docs under ROOTS, newest first. A path is the file's real path, so a
  link out of its root is left out."
  [roots]
  (let [found (for [root roots
                    :let [[dir glob] (if (string? root) [root "**.html"] root)
                          dir (expand dir)]
                    :when (fs/directory? dir)
                    :let [real-dir (str (fs/real-path dir))]
                    f (fs/glob dir glob)
                    :let [path (str (fs/real-path f))]
                    :when (and (str/ends-with? path ".html") (fs/regular-file? path) (under? real-dir path))]
                path)]
    (->> (distinct found)
         (keep #(try (entry %) (catch Throwable _ nil)))
         (sort-by :modified #(compare %2 %1))
         vec)))

(defn find-doc
  "The doc at exactly PATH among the docs under ROOTS, or nil."
  [roots path]
  (some #(when (= path (:path %)) %) (listing roots)))
