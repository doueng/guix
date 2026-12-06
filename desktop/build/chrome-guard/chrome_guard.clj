;; What may not touch the person's own Chrome or segel session (T263, T341).
;; Shared by shim.bb, which stands in for segel, pkill, killall, kill and
;; flatpak while guard.bb runs a suite, and by guard.bb itself.
(ns chrome-guard
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(defn cmdline
  "PID's argv, or nil once it is gone."
  [pid]
  (try (let [s (slurp (str "/proc/" pid "/cmdline"))]
         (when (seq s) (str/split s #"\u0000")))
       (catch Exception _ nil)))

(defn user-chrome?
  "Whether ARGV starts the person's own Chrome: the Flatpak's chrome, or the
  bwrap that runs it, on the default profile. A test's Chrome has its own
  --user-data-dir or runs --headless; one with neither uses the person's
  profile, which a test must not do either. Chrome's child processes, which
  carry --type, belong to whichever browser started them."
  [argv]
  (boolean
   (and (seq argv)
        (some #(re-find #"(^|/)chrome$" %)
              (cons (first argv) (take 1 (rest (drop-while #(not= "--" %) argv)))))
        (not-any? #(or (str/starts-with? % "--type=") (str/starts-with? % "--headless")
                       (and (str/starts-with? % "--user-data-dir")
                            (not (re-matches #"--user-data-dir=.*/\.var/app/com\.google\.Chrome/config/google-chrome/?" %))))
                  argv))))

(defn pids []
  (keep #(parse-long (str (fs/file-name %))) (fs/list-dir "/proc")))

(defn stat
  "PID's {:ppid :pgid}, or nil once it is gone."
  [pid]
  (try (let [[_ ppid pgid] (str/split (last (str/split (slurp (str "/proc/" pid "/stat")) #"\) ")) #" ")]
         {:ppid (parse-long ppid) :pgid (parse-long pgid)})
       (catch Exception _ nil)))

(defn pgid [pid] (:pgid (stat pid)))

(defn protected
  "The pids of the person's Chrome now, the guard's stand-in among them: each
  browser with the bwraps around it and every process under them."
  []
  (let [procs (into {} (keep #(when-let [a (cmdline %)] (when-let [s (stat %)] [% (assoc s :argv a)]))) (pids))
        bwrap? #(some->> (get-in procs [% :argv 0]) (re-find #"(^|/)bwrap$"))
        top (fn [p] (loop [p p] (let [up (get-in procs [p :ppid])] (if (and up (bwrap? up)) (recur up) p))))
        tops (set (map top (filter #(user-chrome? (:argv (procs %))) (keys procs))))
        kids (group-by (comp :ppid procs) (keys procs))]
    (loop [todo (vec tops) seen #{}]
      (if-let [p (peek todo)]
        (recur (into (pop todo) (remove seen (kids p))) (conj seen p))
        seen))))

;; ---- verdicts: nil lets the call through, a string refuses it ----

(def wm-kill
  "A segel form that closes a window or ends the session."
  #"close-focused!|segel\.core/close!|\(close!|\((segel\.\w+/)?(quit|exit)!?[\s)]")

(def default-segel-socket "/tmp/segel.sock")

(defn segel-verdict
  "ARGS to segel with SOCKET, the SEGEL_SOCKET in its environment, while the
  person's segel listens on USER-SOCKET."
  [args socket user-socket]
  (let [target (or (not-empty socket) default-segel-socket)]
    (when (and (= "ctl" (first args))
               (= target (or (not-empty user-socket) default-segel-socket))
               (some #(re-find wm-kill %) (rest args)))
      (str "segel " (str/join " " args) " would close windows in your own segel"))))

(defn signal-arg? [a]
  (boolean (re-matches #"-([0-9]+|[A-Z][A-Z0-9+-]*)" a)))

(defn pgrep-args
  "pkill's ARGS as pgrep takes them: without the signal."
  [args]
  (loop [[a & more] args out []]
    (cond (nil? a) out
          (= "--signal" a) (recur (next more) out)
          (str/starts-with? a "--signal=") (recur more out)
          (signal-arg? a) (recur more out)
          :else (recur more (conj out a)))))

(defn kill-targets
  "The pids and process groups (negative) that kill ARGS names."
  [args]
  (loop [[a & more] args out [] opts? true]
    (cond (nil? a) out
          (and opts? (= "--" a)) (recur more out false)
          (and opts? (#{"-s" "-n"} a)) (recur (next more) out true)
          (and opts? (or (signal-arg? a) (= "-l" a) (= "-L" a))) (recur more out true)
          :else (recur more (if-let [n (parse-long a)] (conj out n) out) opts?))))

(defn kill-verdict
  "kill ARGS when PROTECTED are the person's Chrome pids and PGID-OF gives a
  pid's process group."
  [args protected pgid-of]
  (let [hit (filter (fn [t] (if (neg? t)
                              (some #(= (- t) (pgid-of %)) protected)
                              (protected t)))
                    (kill-targets args))]
    (when (seq hit)
      (str "kill " (str/join " " args) " names your Chrome (" (str/join " " hit) ")"))))

(defn match-verdict
  "TOOL (pkill or killall) with ARGS whose matches are MATCHED."
  [tool args matched protected]
  (when-let [hit (seq (filter protected matched))]
    (str tool " " (str/join " " args) " matches your Chrome (" (str/join " " (sort hit)) ")")))

;; ---- hazards: code that could reach the person's session, for lint.bb ----

(def hazard-rules
  [{:why "closes windows in a segel, or ends it; a test must use its own nested segel (brygga.nested-segel) or sway session and stop it by pid"
    :when #"\bsegel\b\W+ctl\b|segel/ctl|segel-ctl"
    :match #"close-focused!|segel\.core/close!|\((segel\.\w+/)?(quit|exit)!?[\s)]"}
   {:why "matches Chrome by name; kill a test's Chrome by its pid, or by its own --user-data-dir"
    :when #"(?i)\b(pkill|killall)\b"
    :match #"(?i)chrom"
    :unless #"user-data-dir"}
   {:why "flatpak kill stops the person's Flatpak Chrome; kill a test's Chrome by its pid"
    :when #"(?i)flatpak"
    :match #"(?i)flatpak\W+kill\b"}])

(def hazard-ok
  "On the line or the one above it: why the call is safe, as when it only reaches
  a session or process the test started."
  #"chrome-guard: ok")

(defn hazards
  "[line-number why] for each line of TEXT that could close the person's Chrome
  or a window of their segel."
  [text]
  (for [[i [above line]] (map-indexed vector (partition 2 1 (cons "" (str/split-lines text))))
        :when (not (or (re-find hazard-ok line) (re-find hazard-ok above)))
        {:keys [why when match unless]} hazard-rules
        :when (and (re-find when line) (re-find match line) (not (and unless (re-find unless line))))]
    [(inc i) why]))

(defn hazard-file?
  "Whether lint scans tracked file F: code, outside the guard itself and the
  person's own segel config, whose binds close windows on purpose."
  [f]
  (and (or (re-find #"\.(clj|cljs|cljc|bb|edn|mjs|js|ts|scm|el|lua|fnl|py)$" f)
           (re-find #"^desktop/bin/[^/]+$" f))
       (not (re-find #"^desktop/build/chrome-guard/|^desktop/configs/segel/" f))))

(defn flatpak-verdict [args]
  (when (some #{"kill"} args)
    (str "flatpak " (str/join " " args) " stops Flatpak apps, your Chrome among them")))
