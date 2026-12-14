(ns resume
  "Rex's Program Resume Protocol (OSC 7577, spec rev 0.5): how a program in a
  Rex pane tells Rex the command that brings it back after the server or the
  machine restarts. https://www.superlogical.com/rex/docs/build/program-resume

  Rex puts a random token in OSC7577_TOKEN of each pane's first process. A
  report is `ESC ] 7577 ; pid=P:time=T:argv=B64,B64..[:cwd=B64]:mac=M ESC \\`
  written to the pane, where M is the SHA-256 of the body before `:mac=`, a
  colon and the token. Rex keeps the record while pid P lives and resumes it
  after a restart when a rule in ~/.config/rex/init.lua trusts the argv and
  P's argv0 names argv's program. Rex reads P's argv0 when the report
  arrives, so a launcher that execs its program reports after the exec:
  exec! does that. desktop/configs/rex/init.lua holds the rules."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str])
  (:import [java.security MessageDigest]
           [java.util Base64]))

(def token-var "OSC7577_TOKEN")

(def ^:private lib-dir (some-> *file* fs/real-path fs/parent str))

(defn token
  "The pane's token from ENV (default the process's), or nil when it is
  missing or malformed, in which case nothing is reported."
  ([] (token (System/getenv)))
  ([env] (let [t (get env token-var)]
           (when (and t (re-matches #"[A-Za-z0-9_-]{22,64}" t)) t))))

(defn- b64 [^String s] (.encodeToString (Base64/getEncoder) (.getBytes s "UTF-8")))

(defn- hex-sha256 [^String s]
  (let [d (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) d))))

(defn reportable?
  "Whether S can travel in a report: no C0 or C1 control characters or DEL."
  [s]
  (and (string? s) (not (re-find #"[\x00-\x1f\x7f-\x9f]" s))))

(def max-bytes "The spec's minimum limit for a whole sequence." 2048)
(def max-args "The spec's minimum limit for argv's elements." 64)

(defn body
  "The body of REPORT before `:mac=`: {:pid :time :argv [program arg...]
  :cwd abs-dir} or {:pid :time :clear true}. nil when it cannot be reported:
  a program that is empty or starts with -, a relative program path or cwd,
  a control character, or more than 64 elements."
  [{:keys [pid time argv cwd clear]}]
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

(defn sequence-for
  "The whole OSC 7577 sequence of REPORT signed with TOKEN, or nil when the
  report cannot be made or exceeds 2048 bytes."
  [report token]
  (when-let [b (body report)]
    (let [s (str "\u001b]7577;" b ":mac=" (hex-sha256 (str b ":" token)) "\u001b\\")]
      (when (<= (count (.getBytes s "UTF-8")) max-bytes) s))))

(defn now [] (quot (System/currentTimeMillis) 1000))

(defn tty
  "The terminal on stdin, as /dev/pts/N, or nil when stdin is not one."
  []
  (let [t (try (str (fs/read-link "/proc/self/fd/0")) (catch Exception _ nil))]
    (when (and t (str/starts-with? t "/dev/pts/")) t)))

(defn report!
  "Write REPORT ({:pid :argv :cwd} or {:pid :clear true}, :time defaults to
  now) to TTY, signed with the pane's token. Returns the sequence written, or
  nil when there is no token, no terminal or the report cannot be made."
  ([report] (report! report {}))
  ([report {:keys [env tty] :or {tty (tty)}}]
   (let [t (token (or env (System/getenv)))
         s (when (and t tty) (sequence-for (update report :time #(or % (now))) t))]
     (when s
       ;; A stream, not spit: snabb's spit cannot write to a terminal device
       ;; ("write failed: /dev/pts/N"), which silently stopped every report.
       (with-open [o (java.io.FileOutputStream. (str tty))]
         (.write o (.getBytes ^String s "UTF-8")))
       s))))

(defn- launcher?
  "Whether F is a launcher of this kind (a script that looks its program up
  here), such as another checkout's copy of SELF: two of them on PATH would
  exec each other for ever."
  [f]
  (try (with-open [in (java.io.FileInputStream. (str f))]
         (let [buf (byte-array 4096)
               n (.read in buf)
               head (if (pos? n) (String. buf 0 n "ISO-8859-1") "")]
           (and (str/starts-with? head "#!") (str/includes? head "resume/program"))))
       (catch Exception _ false)))

(defn program
  "The first NAME on PATH that is not the launcher at SELF, by real path,
  nor another such launcher, as a launcher that shares its program's name
  finds the program."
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

(defn report-after-exec!
  "Wait up to 5 s for PID to exec away from EXE, then report REPORT on TTY.
  The background half of exec!."
  [pid exe0 tty report]
  (loop [n 0]
    (when (and (< n 100) (= exe0 (exe pid)))
      (Thread/sleep 50)
      (recur (inc n))))
  (when (exe pid)
    (report! (assoc report :pid pid) {:tty tty})))

(defn exec!
  "Replace this process with ARGV, a command found on PATH or an absolute
  path, with the token taken out of its environment; and, when this runs in
  a Rex pane on a terminal, have a background process report REPORT's :argv
  and :cwd for this pid once the exec is done, so Rex sees the program and
  not this launcher. :arg0 sets the program's argv[0], which Rex matches
  against REPORT's program when it is a launcher's name."
  [{:keys [argv report arg0 env]}]
  (let [env (or env (into {} (System/getenv)))
        pid (.pid (java.lang.ProcessHandle/current))
        tty (tty)]
    (when (and report (token env) tty (body (assoc report :pid pid :time (now))))
      ;; sh backgrounds the reporter and exits, so init reaps it, not ARGV.
      ;; The token reaches it through the environment, never its arguments.
      @(p/process {:env env}
                  "sh" "-c" "\"$@\" </dev/null >/dev/null 2>&1 &" "sh"
                  "snabb" "-cp" lib-dir "-e"
                  (pr-str (list 'do '(require 'resume)
                                (list 'resume/report-after-exec! pid (exe pid) tty (select-keys report [:argv :cwd]))))))
    (apply p/exec (cond-> {:env (dissoc env token-var)} arg0 (assoc :arg0 arg0)) argv)))
