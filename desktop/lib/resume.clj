;; Program Resume Protocol (OSC 7577), as Kaj implements it (~/projects/kaj/src/osc7577.zig,
;; wire-compatible with https://www.superlogical.com/rex/docs/build/program-resume).
(ns resume
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str])
  (:import [java.security MessageDigest]
           [java.util Base64]))

(def token-var "OSC7577_TOKEN")

(def ^:private lib-dir (some-> *file* fs/real-path fs/parent str))

(defn token
  ([] (token (System/getenv)))
  ([env] (let [t (get env token-var)]
           (when (and t (re-matches #"[A-Za-z0-9_-]{22,64}" t)) t))))

(defn- b64 [^String s] (.encodeToString (Base64/getEncoder) (.getBytes s "UTF-8")))

(defn- hex-sha256 [^String s]
  (let [d (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) d))))

(defn reportable? [s]
  (and (string? s) (not (re-find #"[\x00-\x1f\x7f-\x9f]" s))))

(def max-bytes 2048)
(def max-args 64)

(defn body [{:keys [pid time argv cwd clear]}]
  (let [[program] argv]
    (cond
      (not (and (pos-int? pid) (pos-int? time))) nil
      clear (str "pid=" pid ":time=" time ":clear=1")
      (or (str/blank? program) (str/starts-with? program "-")
          (and (str/includes? program "/") (not (str/starts-with? program "/")))
          (> (count argv) max-args) (not (every? reportable? argv))
          (and cwd (not (and (reportable? cwd) (str/starts-with? cwd "/"))))) nil
      :else (str "pid=" pid ":time=" time ":argv=" (str/join "," (map b64 argv))
                 (when cwd (str ":cwd=" (b64 cwd)))))))

(defn sequence-for [report token]
  (when-let [b (body report)]
    (let [s (str "\u001b]7577;" b ":mac=" (hex-sha256 (str b ":" token)) "\u001b\\")]
      (when (<= (count (.getBytes s "UTF-8")) max-bytes) s))))

(defn now [] (quot (System/currentTimeMillis) 1000))

(defn tty []
  (let [t (try (str (fs/read-link "/proc/self/fd/0")) (catch Exception _ nil))]
    (when (and t (str/starts-with? t "/dev/pts/")) t)))

(defn report!
  ([report] (report! report {}))
  ([report {:keys [env tty] :or {tty (tty)}}]
   (let [t (token (or env (System/getenv)))
         s (when (and t tty) (sequence-for (update report :time #(or % (now))) t))]
     (when s
       (with-open [o (java.io.FileOutputStream. (str tty))]
         (.write o (.getBytes ^String s "UTF-8")))
       s))))

(defn- launcher? [f]
  (try (with-open [in (java.io.FileInputStream. (str f))]
         (let [buf (byte-array 4096)
               n (.read in buf)
               head (if (pos? n) (String. buf 0 n "ISO-8859-1") "")]
           (and (str/starts-with? head "#!") (str/includes? head "resume/program"))))
       (catch Exception _ false)))

(defn program
  ([name self] (program name self (System/getenv "PATH")))
  ([name self path]
   (let [me (str (fs/real-path self))]
     (some (fn [dir]
             (let [f (fs/path dir name)]
               (when (and (fs/executable? f) (not (fs/directory? f)) (not= me (str (fs/real-path f)))
                          (not (launcher? f)))
                 (str f))))
           (str/split (or path "") #":")))))

(defn- exe [pid] (try (str (fs/read-link (str "/proc/" pid "/exe"))) (catch Exception _ nil)))

;; Kaj checks the program's argv[0] when OSC 7577 arrives, so report after exec.
(defn report-after-exec! [pid exe0 tty report]
  (loop [n 0]
    (when (and (< n 100) (= exe0 (exe pid)))
      (Thread/sleep 50)
      (recur (inc n))))
  (when (exe pid)
    (report! (assoc report :pid pid) {:tty tty})))

(defn exec! [{:keys [argv report arg0 env]}]
  (let [env (or env (into {} (System/getenv)))
        pid (.pid (java.lang.ProcessHandle/current))
        tty (tty)]
    (when (and report (token env) tty (body (assoc report :pid pid :time (now))))
      @(p/process {:env env}
                  "sh" "-c" "\"$@\" </dev/null >/dev/null 2>&1 &" "sh"
                  "snabb" "-cp" lib-dir "-e"
                  (pr-str (list 'do '(require 'resume)
                                (list 'resume/report-after-exec! pid (exe pid) tty (select-keys report [:argv :cwd]))))))
    (apply p/exec (cond-> {:env (dissoc env token-var)} arg0 (assoc :arg0 arg0)) argv)))
