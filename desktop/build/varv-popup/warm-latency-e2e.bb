#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[babashka.process :as p]
         '[cheshire.core :as json] '[clojure.edn] '[clojure.string :as str])
(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/absolutize *file*)))))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[nested-segel :as nested] '[test-env :as te])

(def budget-ms 50)
(def runs (parse-long (or (first *command-line-args*) "5")))
(def class "dev.engstrand.VarvPopup")
(defn now [] (/ (System/nanoTime) 1e6))

(defn wait-until
  "te/eventually, polled often enough to time a popup."
  ([f] (te/eventually f te/patience-ms 50))
  ([f poll-ms] (te/eventually f te/patience-ms poll-ms)))

(let [tmp (str (fs/create-temp-dir {:prefix "popup-warm-"}))
      display (str "popup-warm-" (.pid (java.lang.ProcessHandle/current)))
      td (str root "/desktop/bin/test-display")
      _ (p/sh td "--name" display "--size" "1600x1000" "start")
      v (nested/start! tmp display (str root "/desktop/configs/segel")
                       {"HOME" (System/getProperty "user.home") "SEGEL_NO_AUTOSTART" "1"})
      ctl (fn [form] (let [s (with-open [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of ^String (:socket v)))]
                              (let [out (java.nio.channels.Channels/newOutputStream ch)
                                    in (java.io.BufferedReader. (java.io.InputStreamReader. (java.nio.channels.Channels/newInputStream ch)))]
                                (.write out (.getBytes (str (pr-str form) "\n"))) (.flush out) (.shutdownOutput ch) (.readLine in)))]
                       (try (clojure.edn/read-string s) (catch Exception _ s))))
      shown #(first (filter (fn [c] (and (= class (:class c)) (every? pos? (:size c))))
                            (json/parse-string (let [r (ctl [:hyprctl "clients"])] (if (string? r) r (json/generate-string r))) true)))
      stashed #(vec (filter (fn [w] (= class (:class w))) (ctl '(segel.main/stashed))))
      user-run (System/getenv "XDG_RUNTIME_DIR")
      run (str (fs/create-dirs (fs/path tmp "run")))
      _ (fs/set-posix-file-permissions run "rwx------")
      home (str (fs/create-dirs (fs/path tmp "home")))
      kaj (or (not-empty (System/getenv "VARV_POPUP_KAJ")) (str (fs/which "kaj")))
      in-run (fn [& cmd]
               (into [td "--name" display "exec" "--"
                      "env" "-u" "KAJ_SOCKET" "-u" "KAJ_PROFILE" "-u" "KAJ_PANE" "-u" "KAJ_NATIVE_FD" "-u" "KAJ_FOCUS" "-u" "TERM_PROGRAM" "-u" "XDG_STATE_HOME"
                      (str "HOME=" home) (str "TERN_VARV_SRC=" root "/projects/varv/src") (str "VARV_POPUP_KAJ=" kaj)
                      (str "SEGEL_SOCKET=" (:socket v)) (str "XDG_RUNTIME_DIR=" run) (str "WAYLAND_DISPLAY=" (fs/path user-run (:wayland v)))
                      (str "SGTG2_SOCKET=" (fs/path user-run (str "segel-sgtg2-" (:wayland v) ".sock")))]
                     cmd))
      warm (apply p/process {:out :discard :err (str tmp "/warm.err")} (in-run (str root "/desktop/bin/varv-popup") "--warm"))
      results (atom [])
      replaced (atom [])
      loops (atom [warm])
      waits-on (fn [state] (wait-until #(str/includes? (slurp (str tmp "/warm2.err")) (str "it is " state))))
      replace-loop! (fn []
                      (doseq [h (cons (.toHandle (:proc (peek @loops))) (iterator-seq (.iterator (.descendants (.toHandle (:proc (peek @loops)))))))
                              :let [argv (str/split (try (String. (fs/read-all-bytes (str "/proc/" (.pid h) "/cmdline"))) (catch Exception _ "")) #"\u0000")]
                              :when (and (re-find #"(^|/)snabb$" (first argv)) (some #(str/ends-with? % "/varv-popup") argv))]
                        (.destroy h)
                        (wait-until #(not (.isAlive h))))
                      (swap! loops conj (apply p/process {:out :discard :err (str tmp "/warm2.err")}
                                               (in-run (str root "/desktop/bin/varv-popup") "--warm" "--replace"))))]
  (try
    (dotimes [i runs]
      (let [ready (wait-until #(= 1 (count (stashed))))
            id (:id (first (stashed)))
            _ (when-not id
                (throw (ex-info (str "run " i ": no stashed warm popup appeared (windows=" (pr-str (ctl '(segel.main/windows))) ")") {})))
            t0 (now)
            _ (ctl (list 'segel.main/unstash! id))
            at (when (wait-until shown 3) (now))
            ms (when at (- at t0))]
        (println (format "run %d: %s" i (if ms (format "shown in %.1f ms" ms) (if ready "never shown" "nothing stashed"))))
        (swap! results conj ms)
        ;; test-hygiene: ok, warm-loop treats popups open <1s as crashes
        (Thread/sleep 1200)
        (ctl (list 'segel.core/close! id))
        (when-not (wait-until #(nil? (shown)))
          (throw (ex-info (str "run " i ": popup " id " did not close") {})))))
    (wait-until #(= 1 (count (stashed))))
    (let [left (:id (first (stashed)))]
      (when-not left (throw (ex-info "no stashed popup left before replace-loop!" {})))
      (replace-loop!)
      (swap! replaced conj ["the new loop waits for the unseen popup the old one left, which stays, alone"
                            (and (waits-on "unseen") (= [left] (map :id (stashed))))])
      (ctl (list 'segel.main/unstash! left))
      (swap! replaced conj ["it shows, and the new loop waits on, with no second one beside it"
                            (and (waits-on "open") (some? (shown)) (empty? (stashed)))])
      (ctl (list 'segel.core/close! left))
      (swap! replaced conj ["once it closes, the new loop starts the next"
                            (some? (wait-until #(when-let [n (:id (first (stashed)))] (not= left n))))]))
    (finally
      (when (some (comp not second) @replaced)
        (doseq [f ["warm.err" "warm2.err"]]
          (let [p (str tmp "/" f)]
            (when (fs/exists? p) (println (str "--- " f " ---\n" (slurp p)))))))
      (run! te/stop! @loops)
      (let [pid (fs/path run "kaj" "kaj.pid")]
        (when (fs/exists? pid) (p/sh "kill" (str/trim (slurp (str pid))))))
      (nested/stop! v)
      (p/sh td "--name" display "stop")
      (fs/delete-tree tmp)))
  (let [ms @results
        median (when (every? some? ms) (nth (sort ms) (quot (count ms) 2)))]
    (doseq [[label ok] @replaced] (println (if ok "ok  " "FAIL") label))
    (when-not (and (= 3 (count @replaced)) (every? second @replaced)) (System/exit 1))
    (if (and median (<= median budget-ms))
      (println "OK: every warm popup showed, at the median within" budget-ms "ms:" (str/join " " (map #(format "%.1f" %) ms)))
      (do (println "FAIL: median over" budget-ms "ms, or a popup missing:" (pr-str ms)) (System/exit 1)))))
