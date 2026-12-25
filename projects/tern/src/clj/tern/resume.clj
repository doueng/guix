(ns tern.resume
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [tern.api :as t]))

(def token-var "OSC7577_TOKEN")
(def max-age-ms (* 30 24 3600 1000))

(defn token
  [env]
  (let [s (get env token-var)]
    (when (and s (re-matches #"[A-Za-z0-9_-]{22,64}" s)) s)))

(defn- b64 [^String s] (.encodeToString (java.util.Base64/getEncoder) (.getBytes s "UTF-8")))

(defn- hex-sha256 [^String s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) d))))

(defn- reportable? [s] (and (string? s) (not (re-find #"[\x00-\x1f\x7f-\x9f]" s))))

(defn sequence-for
  [{:keys [pid time argv cwd clear]} token]
  (let [body (cond
               clear (str "pid=" pid ":time=" time ":clear=1")
               (and (seq argv) (every? reportable? argv)
                    (or (nil? cwd) (and (reportable? cwd) (str/starts-with? cwd "/"))))
               (str "pid=" pid ":time=" time ":argv=" (str/join "," (map b64 argv))
                    (when cwd (str ":cwd=" (b64 cwd)))))
        s (when body (str "\u001b]7577;" body ":mac=" (hex-sha256 (str body ":" token)) "\u001b\\"))]
    (when (and s (<= (count (.getBytes ^String s "UTF-8")) 2048)) s)))

(defn dir []
  (str (or (not-empty (System/getenv "XDG_STATE_HOME")) (str (System/getenv "HOME") "/.local/state")) "/tern/resume"))

(defonce state
  (atom nil))

(defn file [] (:file @state))

(defn- now-s [] (quot (System/currentTimeMillis) 1000))
(defn- pid [] (.pid (java.lang.ProcessHandle/current)))

(defn- abs [p] (.getAbsolutePath (java.io.File. (str p))))

(defn- chmod! [p mode]
  (java.nio.file.Files/setPosixFilePermissions (.toPath (java.io.File. (str p)))
                                               (java.nio.file.attribute.PosixFilePermissions/fromString mode)))

(defn- private-dir! [d]
  (.mkdirs (java.io.File. (str d)))
  (chmod! d "rwx------"))

(defn- write-private! [path s]
  (let [tmp (java.io.File. (str path ".tmp"))]
    (spit tmp "")
    (chmod! tmp "rw-------")
    (spit tmp s)
    (.renameTo tmp (java.io.File. (str path)))))

(defn read-session
  [f]
  (try (let [m (edn/read-string (slurp (str f)))] (when (map? m) m)) (catch Throwable _ nil)))

(defn session
  []
  (let [cur (t/buffer)
        cursors (cond-> (:cursors @state) (:path cur) (assoc (abs (:path cur)) (tern.core/cursor)))]
    {:files (vec (for [b (tern.core/buffers) :when (:path b) :let [p (abs (:path b))]]
                   {:path p :cursor (get cursors p 0)}))
     :current (some-> (:path cur) abs)}))

(defonce ^:private facts-ring (atom nil))
(defonce ^:private facts-ring-tried? (atom false))

(defn- facts-fn [sym]
  (when-let [ns-obj (find-ns 'snabb.facts)]
    (ns-resolve ns-obj sym)))

(defn- ensure-facts-ring! []
  (when (and (find-ns 'snabb.facts) (not= "1" (System/getenv "VIRKE_FACTS_DISABLE")))
    (or @facts-ring
        (when-not @facts-ring-tried?
          (reset! facts-ring-tried? true)
          (try
            (let [rh ((facts-fn 'ring-open) "tern" 6)]
              (reset! facts-ring rh)
              rh)
            (catch Throwable _ nil))))))

(defn- pane-entity-id []
  (when-let [eid-fn (facts-fn 'entity-id)]
    (eid-fn "tern/pane" (or (System/getenv "KAJ_PANE")
                            (some-> (file) str)
                            (str "pid-" (pid))))))

(defn emit-facts-session!
  [s]
  (when-let [rh (ensure-facts-ring!)]
    (when-let [push! (facts-fn 'ring-push!)]
      (when-let [eid (pane-entity-id)]
        (try
          (push! rh eid :tern/session s :keyframe)
          (when-let [cur (:current s)]
            (push! rh eid :tern/active-file cur :keyframe)
            (when-let [c (some #(when (= cur (:path %)) (:cursor %)) (:files s))]
              (push! rh eid :tern/cursor (long c) :keyframe)))
          (push! rh eid :tern/cwd (System/getProperty "user.dir") :keyframe)
          (catch Throwable _ nil))))))

(defn save!
  []
  (when-let [f (file)]
    (let [cur (t/buffer)]
      (when (:path cur) (swap! state assoc-in [:cursors (abs (:path cur))] (tern.core/cursor))))
    (let [s (session)]
      (when (not= s (:saved @state))
        (write-private! f (pr-str s))
        (emit-facts-session! s)
        (swap! state assoc :saved s)))))

(defn open-session!
  [{:keys [files current]}]
  (let [n (count (for [{:keys [path cursor]} files
                       :when (.exists (java.io.File. (str path)))]
                   (do (tern.core/open! path)
                       (try (tern.core/set-cursor! cursor) (catch Throwable _ nil))
                       path)))]
    (when-let [b (and current (some #(when (= current (some-> (:path %) abs)) %) (tern.core/buffers)))]
      (tern.core/show-buffer! (:handle b)))
    n))

(defn report!
  []
  (when-let [{:keys [file token]} @state]
    (when-let [s (sequence-for {:pid (pid) :time (now-s) :argv ["tern" "--resume" file]
                                :cwd (System/getProperty "user.dir")}
                               token)]
      (tern.core/term-write! s))))

(defn quit!
  []
  (when-let [{:keys [file token]} @state]
    (when-let [s (sequence-for {:pid (pid) :time (now-s) :clear true} token)]
      (tern.core/term-write! s))
    (.delete (java.io.File. (str file)))
    (reset! state nil)))

(defn- prune!
  [keep]
  (let [old (- (System/currentTimeMillis) max-age-ms)]
    (doseq [f (or (.listFiles (java.io.File. (dir))) [])
            :when (and (str/ends-with? (.getName f) ".edn") (not= (str f) keep) (< (.lastModified f) old))]
      (.delete f))))

(defn- new-file []
  (let [r (java.security.SecureRandom.)]
    (str (dir) "/" (apply str (repeatedly 16 #(Integer/toHexString (.nextInt r 16)))) ".edn")))

(defn start!
  [f]
  (when-let [tok (and (not (System/getenv "TERN_VARV")) (not (System/getenv "TERN_BBH")) (not (System/getenv "TERN_UTKIK"))
                      (token (System/getenv)))]
    (let [f (or (when (and f (str/starts-with? (str f) (str (dir) "/"))) (str f)) (new-file))]
      (private-dir! (dir))
      (prune! f)
      (reset! state {:file f :token tok})
      (save!)
      (report!)
      (t/every! ::save 1000 save!))))

(defn resume!
  [f]
  (let [s (read-session f)
        n (if s (open-session! s) 0)]
    (when s (try (.setLastModified (java.io.File. (str f)) (System/currentTimeMillis)) (catch Throwable _ nil)))
    (when (pos? n) (t/message (str "resumed: " n " file" (when (not= 1 n) "s") " back")))
    n))

(defn resume-fact!
  ([pane-key] (resume-fact! pane-key nil))
  ([pane-key t-ns]
   (when-let [open-f (facts-fn 'open)]
     (let [h (open-f)]
       (try
         (let [eid ((facts-fn 'entity-id) "tern/pane" (str pane-key))
               s ((facts-fn 'as-of) h eid :tern/session t-ns)]
           (if (map? s) (open-session! s) 0))
         (finally ((facts-fn 'close!) h)))))))
