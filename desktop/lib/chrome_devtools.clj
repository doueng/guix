(ns chrome-devtools
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

;; --remote-debugging-pipe sets navigator.webdriver unless AutomationControlled is disabled.
(def flags ["--remote-debugging-pipe" "--enable-unsafe-extension-debugging"
            "--disable-blink-features=AutomationControlled"])

(defn dir []
  (or (System/getenv "CHROME_DEVTOOLS_DIR")
      (str (or (System/getenv "XDG_RUNTIME_DIR") (str "/run/user/" (str/trim (:out (p/sh "id" "-u")))))
           "/chrome-devtools")))

(defn held? [d]
  (let [target (str (fs/path d "in"))]
    (boolean (some (fn [pid-dir]
                     ;; /proc/<pid>/fd entries vanish mid-scan.
                     (some #(= target (try (str (fs/read-link %)) (catch Exception _ nil)))
                           (try (fs/list-dir (fs/path pid-dir "fd")) (catch Exception _ []))))
                   (filter #(re-matches #"\d+" (str (fs/file-name %))) (fs/list-dir "/proc"))))))

(defn prepare! [d]
  (fs/create-dirs d)
  (fs/set-posix-file-permissions d "rwx------")
  (doseq [f ["in" "out"]] (fs/delete-if-exists (fs/path d f)))
  (p/check (p/process "mkfifo" "-m" "600" (str (fs/path d "in")) (str (fs/path d "out")))))

;; Chrome's --remote-debugging-pipe uses fds 3/4; <> keeps both FIFO ends open so Chrome never reads EOF.
(defn wrap [argv d]
  (into ["bash" "-c" "d=$1; shift; exec \"$@\" 3<>\"$d/in\" 4<>\"$d/out\"" "chrome-devtools" (str d)] argv))

;; Java/bb FIFO opens block even read-write; bash <> opens do not.
(def ^:private exchange
  "d=$1 msg=$2 id=$3
exec 3<>\"$d/in\" 4<>\"$d/out\"
printf '%s\\0' \"$msg\" >&3
while IFS= read -r -d '' m <&4; do
  case $m in *'\"id\":'\"$id\"[,}]*) printf '%s' \"$m\"; exit 0;; esac
done
exit 1")

(defn call! [d method params & {:keys [timeout-ms session] :or {timeout-ms 30000}}]
  (when (fs/exists? (fs/path d "in"))
    (let [id (+ 1 (rand-int Integer/MAX_VALUE))
          msg (json/generate-string (cond-> {:id id :method method :params params} session (assoc :sessionId session)))
          {:keys [exit out]} (p/sh "flock" (str (fs/path d "lock"))
                                   "timeout" (str (max 1 (long (Math/ceil (/ timeout-ms 1000.0)))))
                                   "bash" "-c" exchange "chrome-devtools" (str d) msg (str id))]
      (when (zero? exit)
        (let [m (json/parse-string out true)] (when (= id (:id m)) m))))))

(defn load-unpacked! [d path & opts]
  (when-let [r (apply call! d "Extensions.loadUnpacked" {:path (str path)} opts)]
    (if (:error r) {:error (get-in r [:error :message])} {:id (get-in r [:result :id])})))
