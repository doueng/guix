#!/usr/bin/env snabb
;; State-handoff tests for desktop/bin scripts: notify-replace ID persistence and dmabuf-snapshot request handoff.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.edn :as edn] '[clojure.string :as str])

(def root (str (fs/canonicalize (fs/path (fs/parent (fs/real-path *file*)) "../../.."))))
(def tmp (str (fs/canonicalize (fs/create-temp-dir {:prefix "desktop-scripts-"}))))
(def stubs (str tmp "/bin"))
(def log (str tmp "/calls.edn"))
(def failures (atom 0))
(defn check [what ok] (println (if ok "ok  " "FAIL") what) (when-not ok (swap! failures inc)))

(def notify-stub
  "#!/usr/bin/env snabb
(spit (System/getenv \"STUB_LOG\") (str (pr-str (into [\"notify-send\"] *command-line-args*)) \"\\n\") :append true)
(some-> (System/getenv \"STUB_NOTIFY_SEND_OUT\") print) (flush)
")

(let [f (str stubs "/notify-send")]
  (fs/create-dirs stubs) (spit f notify-stub) (fs/set-posix-file-permissions f "rwxr-xr-x"))

(defn calls [] (if (fs/exists? log) (mapv edn/read-string (str/split-lines (slurp log))) []))
(defn run [script env & args]
  (fs/delete-if-exists log)
  (let [r (apply p/sh {:continue true :in ""
                       :extra-env (merge {"PATH" (str stubs ":" (System/getenv "PATH")) "STUB_LOG" log
                                          "XDG_STATE_HOME" (str tmp "/state")}
                                         env)}
                 "snabb" (str root "/desktop/bin/" script) args)]
    (assoc r :calls (calls))))

(try
  (let [r (run "notify-replace" {} "only-key")]
    (check "notify-replace without notify-send args prints usage and exits 2"
           (and (= 2 (:exit r)) (str/includes? (:err r) "usage") (empty? (:calls r)))))
  (let [a (run "notify-replace" {"STUB_NOTIFY_SEND_OUT" "41\n"} "k" "title" "body")
        b (run "notify-replace" {"STUB_NOTIFY_SEND_OUT" "41\n"} "k" "again")]
    (check "notify-replace persists notification ID under XDG_STATE_HOME and passes -r on replace"
           (and (= [["notify-send" "-p" "title" "body"]] (:calls a))
                (= [["notify-send" "-p" "-r" "41" "again"]] (:calls b)))))

  (let [rh (str tmp "/root-helper")
        none (run "dmabuf-snapshot" {"ROOT_HELPER_RUN" rh})
        _ (fs/create-dirs (str rh "/requests")) _ (fs/create-dirs (str rh "/out"))
        server (future (loop [n 0]
                         (if (fs/exists? (str rh "/requests/dmabuf-snapshot"))
                           (spit (str rh "/out/dmabuf-snapshot.txt") "bufinfo\n")
                           (when (< n 200) (Thread/sleep 25) (recur (inc n)))))) ; test-hygiene: ok, poll request file from child process
        served (run "dmabuf-snapshot" {"ROOT_HELPER_RUN" rh})]
    @server
    (check "dmabuf-snapshot names root-helper when its request dir is missing"
           (and (= 1 (:exit none)) (str/includes? (:err none) "root-helper service")))
    (check "dmabuf-snapshot files a request and prints the new snapshot"
           (and (zero? (:exit served)) (= "bufinfo\n" (:out served)))))
  (finally (fs/delete-tree tmp)))

(System/exit (if (zero? @failures) 0 1))
