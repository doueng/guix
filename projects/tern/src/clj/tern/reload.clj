(ns tern.reload
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [tern.api :as t]))

(defn config-dir []
  (str (or (System/getenv "XDG_CONFIG_HOME") (str (System/getenv "HOME") "/.config")) "/tern"))

(defn init-file [] (str (config-dir) "/init.clj"))

(defn mtime [p] (let [f (java.io.File. (str p))] (when (.exists f) (.lastModified f))))

(defn short-path [p]
  (let [h (System/getenv "HOME")]
    (if (and h (str/starts-with? p (str h "/"))) (str "~" (subs p (count h))) p)))

(defn- skip-blank!
  [r]
  (loop []
    (let [c (.read r)]
      (cond (neg? c) nil
            (or (Character/isWhitespace (char c)) (= c (int \,))) (recur)
            (= c (int \;)) (do (loop [] (let [d (.read r)] (when-not (or (neg? d) (= d 10)) (recur)))) (recur))
            :else (.unread r c)))))

(defn load-forms!
  [p]
  (let [r (clojure.lang.LineNumberingPushbackReader. (java.io.StringReader. (slurp p)))]
    (binding [*ns* (create-ns 'user)
              *file* p]
      (loop []
        (skip-blank! r)
        (let [line (.getLineNumber r)
              at (fn [e] (ex-info (or (ex-message e) (str e)) {:file p :line line} e))
              form (try (read {:eof ::eof} r) (catch Throwable e (throw (at e))))]
          (when-not (= form ::eof)
            (try (eval form) (catch Throwable e (throw (at e))))
            (recur)))))))

(def ^:private state-atoms
  "What a config changes through tern.api: a failed load puts these back."
  [t/commands t/keymaps t/labels t/hooks t/timers t/module-table t/enabled t/settings])

(defonce status
  (atom nil))

(declare register! others)

(defn load-config!
  ([] (load-config! :start true))
  ([how] (load-config! how true))
  ([how register?]
   (let [p (init-file)
         m (mtime p)]
     (swap! t/watched assoc p m)
     (cond
       (nil? m)
       (when (= how :key) (t/message (str "no " (short-path p) ": SPC f p makes one")))

       :else
       (let [before (mapv deref state-atoms)
             t0 (System/nanoTime)
             took #(/ (- (System/nanoTime) t0) 1e6)]
         (try (reset! t/settings t/default-settings)
              (load-forms! p)
              (reset! status {:at (System/currentTimeMillis) :ok? true :ms (took) :mtime m})
              (t/message (if (= how :start)
                           (format "config loaded in %.1f ms" (took))
                           (str (format "config reloaded (%.1f ms)" (took))
                                (when (= how :key)
                                  (let [n (count (others))]
                                    (when (pos? n) (str "; " n " other Tern" (when (> n 1) "s") " too")))))))
              (catch Throwable e
                (doseq [[a v] (map vector state-atoms before)] (reset! a v))
                (let [{:keys [file line]} (ex-data e)
                      where (if line (str (short-path (or file p)) ":" line) (short-path p))
                      msg (str where ": " (or (ex-message e) (str e)))]
                  (reset! status {:at (System/currentTimeMillis) :ok? false :error msg :mtime m})
                  (t/error-message (str msg "; kept the old config")))))
         (when register? (register!))
         (:ok? @status))))))

(defn check-reload!
  []
  (doseq [[p m] @t/watched]
    (let [now (mtime p)]
      (when (not= m now)
        (swap! t/watched assoc p now)
        (cond (not (or (= p (init-file)) (@t/config-files p))) (t/run-hook :file-changed p)
              (nil? now) nil
              (:reload-on-save @t/settings) (load-config! :saved)
              :else (t/message (str (short-path p) " changed: SPC h r r reloads the config")))))))

(defn run-dir []
  (str (or (System/getenv "XDG_RUNTIME_DIR") (str "/tmp/tern-" (System/getProperty "user.name"))) "/tern"))

(defn- real [p]
  (try (str (.toRealPath (.toPath (java.io.File. (str p))) (make-array java.nio.file.LinkOption 0)))
       (catch Throwable _ nil)))

(defn- executable? [p] (let [f (java.io.File. (str p))] (and (.isFile f) (.canExecute f))))

(defn- on-path [name]
  (some #(let [f (str % "/" name)] (when (executable? f) f))
        (str/split (or (System/getenv "PATH") "") #":")))

(defn- launcher
  [argv0 cwd exe]
  (let [path-of (fn [a] (when a
                          (if (str/includes? a "/")
                            (.getPath (.getAbsoluteFile (if (str/starts-with? a "/") (java.io.File. a) (java.io.File. (str cwd) a))))
                            (on-path a))))]
    (or (System/getenv "TERN_EXE")
        (some #(when (and % (= exe (real %))) %) [(path-of argv0) (on-path "tern")])
        (on-path "tern")
        exe)))

(defonce me
  (atom nil))

(defonce restart-status (atom nil))
(defonce handled (atom nil))

(defonce due
  (atom false))

(defonce last-key (atom 0))

(def quiet-ms 2000)

(defn key-seen! [] (reset! last-key (System/currentTimeMillis)))

(defn- write-atomic! [path s]
  (let [tmp (java.io.File. (str path ".tmp"))]
    (spit tmp s)
    (.renameTo tmp (java.io.File. (str path)))))

(defn register!
  []
  (when-let [{:keys [pid] :as m} @me]
    (try (.mkdirs (java.io.File. (run-dir)))
         (write-atomic! (str (run-dir) "/" pid ".edn")
                        (pr-str (assoc m :config @status :restart @restart-status :handled @handled
                                       :varv (or (System/getenv "TERN_VARV") (System/getenv "TERN_BBH"))
                                       :utkik (System/getenv "TERN_UTKIK") :init (init-file))))
         (catch Throwable _ nil))))

(defn unregister! []
  (when-let [{:keys [pid]} @me]
    (.delete (java.io.File. (str (run-dir) "/" pid ".edn")))))

(defn- alive? [pid] (.exists (java.io.File. (str "/proc/" pid))))

(defn others
  []
  (let [mine (:pid @me)]
    (for [f (or (.listFiles (java.io.File. (run-dir))) [])
          :let [n (.getName f)
                pid (some-> (re-find #"^(\d+)\.edn$" n) second parse-long)]
          :when (and pid (not= pid mine) (alive? pid))]
      (or (try (edn/read-string (slurp f)) (catch Throwable _ nil)) {:pid pid}))))

(defn request-file [] (str (run-dir) "/request.edn"))

(defn read-request []
  (try (edn/read-string (slurp (request-file))) (catch Throwable _ nil)))

(defn request!
  [op]
  (let [id (str (System/currentTimeMillis) "-" (or (:pid @me) 0))]
    (.mkdirs (java.io.File. (run-dir)))
    (write-atomic! (request-file) (pr-str {:id id :op op :from (:pid @me)}))
    (reset! handled id)
    (register!)
    id))

(defn new-build
  []
  (let [{:keys [launcher exe exe-mtime]} @me
        now (real launcher)]
    (when (and now (or (not= now exe) (not= (mtime now) exe-mtime)))
      now)))

(defn session
  []
  (let [cur (t/buffer)
        files (vec (for [b (tern.core/buffers) :when (:path b)]
                     (do (tern.core/show-buffer! (:handle b))
                         {:path (:path b) :cursor (tern.core/cursor)})))]
    (tern.core/show-buffer! (:handle cur))
    {:files files :current (:path cur)}))

(defn restore!
  [f]
  (when-let [{:keys [files current]} (try (edn/read-string (slurp f)) (catch Throwable _ nil))]
    (.delete (java.io.File. (str f)))
    (doseq [{:keys [path cursor]} files]
      (when (.exists (java.io.File. (str path)))
        (tern.core/open! path)
        (try (tern.core/set-cursor! cursor) (catch Throwable _ nil))))
    (when (and current (.exists (java.io.File. (str current))))
      (when-let [b (some #(when (= current (:path %)) %) (tern.core/buffers))]
        (tern.core/show-buffer! (:handle b))))
    (t/message (str "restarted on the new build, " (count files) " file" (when (not= 1 (count files)) "s") " back"))))

(defn refusal
  [auto? pending?]
  (let [unsaved (seq (filter :dirty (tern.core/buffers)))
        {:keys [launcher]} @me]
    (cond (and auto? (or pending? (not= :normal (tern.core/mode)) (not= :idle (tern.core/state))))
          "busy: not idle in Normal mode"
          unsaved (str "unsaved text in " (str/join ", " (map :name unsaved)))
          (not (executable? launcher)) (str "no Tern at " launcher))))

(defn restart!
  [& {:keys [auto? pending? register?] :or {register? true}}]
  (when (and (some #(and (:dirty %) (:path %)) (tern.core/buffers))
             (not (and auto? (refusal auto? pending?))))
    (t/ex! "wa"))
  (if-let [why (refusal auto? pending?)]
    (do (when auto? (reset! due true))
        (reset! restart-status (cond-> {:at (System/currentTimeMillis) :refused why}
                                 auto? (assoc :due true)))
        (when register? (register!))
        (if auto?
          (t/message (str "restart: " why "; it restarts on the new build once idle, SPC q r does now"))
          (t/error-message (str "restart: " why)))
        nil)
    (let [resume-file ((requiring-resolve 'tern.resume/file))
          f (or resume-file (str (run-dir) "/restore-" (:pid @me) ".edn"))
          {:keys [launcher argv0]} @me]
      (.mkdirs (java.io.File. (run-dir)))
      (spit f (pr-str (session)))
      (t/run-hook :quit)
      (reset! restart-status {:at (System/currentTimeMillis) :exec launcher})
      (register!)
      (tern.core/exec! launcher [(or argv0 "tern") (if resume-file "--resume" "--restore") f]))))

(defn- handle-request! [{:keys [id op]} pending?]
  (reset! handled id)
  (load-config! :request false)
  (when (= op :refresh)
    (when (new-build)
      (restart! :auto? true :pending? pending? :register? false)))
  (register!))

(defn- check-due!
  [pending?]
  (when (and @due (>= (- (System/currentTimeMillis) @last-key) quiet-ms) (not (refusal true pending?)))
    (if (new-build)
      (when (restart! :auto? true :pending? pending?)
        (reset! due false))
      (reset! due false))))

(defonce request-mtime (atom nil))

(defn check-requests!
  [pending?]
  (let [m (mtime (request-file))]
    (when (not= m @request-mtime)
      (reset! request-mtime m)
      (let [r (read-request)]
        (when (and (:id r) (not= (:id r) @handled))
          (handle-request! r pending?)))))
  (check-due! pending?))

(defn start!
  []
  (let [cmdline (try (slurp "/proc/self/cmdline") (catch Throwable _ ""))
        argv0 (first (str/split cmdline #"\x00"))
        exe (real "/proc/self/exe")]
    (reset! me {:pid (.pid (java.lang.ProcessHandle/current)) :exe exe :exe-mtime (mtime exe)
                :launcher (launcher argv0 (System/getProperty "user.dir") exe) :argv0 argv0
                :started (System/currentTimeMillis)})
    (reset! request-mtime (mtime (request-file)))
    (reset! handled (:id (read-request)))
    (register!)
    (t/add-hook! :quit ::registry unregister!)))
