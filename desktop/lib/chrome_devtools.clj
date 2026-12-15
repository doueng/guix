;; Chrome's DevTools pipe on two FIFOs (T471). Chrome only honours it on a
;; non-default --user-data-dir (Chrome 136+), so chrome-unified gives it only to
;; such a Chrome when CHROME_DEVTOOLS_DIR is set (T494). chrome-unified starts it with
;; --remote-debugging-pipe and its fds 3 and 4 on DIR/in and DIR/out, opened
;; read-write so Chrome itself holds both ends: it never reads EOF, so it does
;; not quit when a caller goes, and any later process can open the FIFOs, send
;; a command and read the answer. Branded Chrome ignores --load-extension, and
;; this pipe is the one way left to load an unpacked extension with no click
;; (Extensions.loadUnpacked, with --enable-unsafe-extension-debugging). No port
;; listens; the FIFOs are the user's alone (0600 in a 0700 dir).
(ns chrome-devtools
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

;; --remote-debugging-pipe alone makes navigator.webdriver true on every page, as
;; for a browser under automation, and Cloudflare's Turnstile then hands the
;; checkbox back on each click, forever (T494). AutomationControlled is that
;; signal, and switching it off keeps the pipe. Chrome shows an "unsupported
;; command-line flag" bar for it once per start.
(def flags ["--remote-debugging-pipe" "--enable-unsafe-extension-debugging"
            "--disable-blink-features=AutomationControlled"])

(defn dir []
  (or (System/getenv "CHROME_DEVTOOLS_DIR")
      (str (or (System/getenv "XDG_RUNTIME_DIR") (str "/run/user/" (str/trim (:out (p/sh "id" "-u")))))
           "/chrome-devtools")))

(defn held?
  "Whether a running process (Chrome) has DIR/in open."
  [d]
  (let [target (str (fs/path d "in"))]
    (boolean (some (fn [pid-dir]
                     ;; Each link alone: fds come and go while a process starts.
                     (some #(= target (try (str (fs/read-link %)) (catch Exception _ nil)))
                           (try (fs/list-dir (fs/path pid-dir "fd")) (catch Exception _ []))))
                   (filter #(re-matches #"\d+" (str (fs/file-name %))) (fs/list-dir "/proc"))))))

(defn prepare!
  "Fresh FIFOs in D, so no answer from an earlier Chrome lingers."
  [d]
  (fs/create-dirs d)
  (fs/set-posix-file-permissions d "rwx------")
  (doseq [f ["in" "out"]] (fs/delete-if-exists (fs/path d f)))
  (p/check (p/process "mkfifo" "-m" "600" (str (fs/path d "in")) (str (fs/path d "out")))))

(defn wrap
  "ARGV run with fds 3 and 4 on D's FIFOs, opened read-write."
  [argv d]
  (into ["bash" "-c" "d=$1; shift; exec \"$@\" 3<>\"$d/in\" 4<>\"$d/out\"" "chrome-devtools" (str d)] argv))

(def ^:private exchange
  "Bash that writes one NUL-terminated message to DIR/in and prints the answer with ID from DIR/out,
  skipping others (answers to a caller that timed out, events). Bash, as bb's opens of a FIFO block
  even read-write; the <> opens here never do."
  "d=$1 msg=$2 id=$3
exec 3<>\"$d/in\" 4<>\"$d/out\"
printf '%s\\0' \"$msg\" >&3
while IFS= read -r -d '' m <&4; do
  case $m in *'\"id\":'\"$id\"[,}]*) printf '%s' \"$m\"; exit 0;; esac
done
exit 1")

(defn call!
  "Sends METHOD with PARAMS to the Chrome holding D's FIFOs and returns its answer
  ({:result ...} or {:error ...}), or nil when none answers within TIMEOUT-MS
  (held? tells sooner whether a Chrome holds them). A lock keeps two callers' answers apart; answers
  to other ids (a caller that timed out) are skipped. SESSION sends it to an attached target."
  [d method params & {:keys [timeout-ms session] :or {timeout-ms 30000}}]
  (when (fs/exists? (fs/path d "in"))
    (let [id (+ 1 (rand-int Integer/MAX_VALUE))
          msg (json/generate-string (cond-> {:id id :method method :params params} session (assoc :sessionId session)))
          {:keys [exit out]} (p/sh "flock" (str (fs/path d "lock"))
                                   "timeout" (str (max 1 (long (Math/ceil (/ timeout-ms 1000.0)))))
                                   "bash" "-c" exchange "chrome-devtools" (str d) msg (str id))]
      (when (zero? exit)
        (let [m (json/parse-string out true)] (when (= id (:id m)) m))))))

(defn load-unpacked!
  "Has the Chrome on D load the unpacked extension in PATH; {:id ...} or {:error ...}, nil when no Chrome answers."
  [d path & opts]
  (when-let [r (apply call! d "Extensions.loadUnpacked" {:path (str path)} opts)]
    (if (:error r) {:error (get-in r [:error :message])} {:id (get-in r [:result :id])})))
