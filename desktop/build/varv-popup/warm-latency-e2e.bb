#!/usr/bin/env snabb
;; Cmd+I's latency budget: in a nested segel (SEGEL_BIN, else the installed
;; one) with this checkout's config, varv-popup --warm keeps a popup started
;; ahead, and Cmd+I's unstash must show it every time, at the median within
;; budget-ms, against a cold start of several hundred. The median, since one run on
;; a busy laptop can lose the CPU for longer than the budget; a slow path is slow
;; in every run. Each close must leave the next one stashed,
;; so the loop keeps working past its first popup.
;; Kaj: VARV_POPUP_KAJ, else kaj on PATH; it must know `kaj ctl window.new`.
;; Usage: snabb desktop/build/varv-popup/warm-latency-e2e.bb [runs]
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
  [f]
  (te/eventually f te/patience-ms 3))

(let [tmp (str (fs/create-temp-dir {:prefix "popup-warm-"}))
      display (str "popup-warm-" (.pid (java.lang.ProcessHandle/current)))
      _ (p/sh "test-display" "--name" display "--size" "1600x1000" "start")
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
      ;; Private temp runtime directory: never write into the user's XDG_RUNTIME_DIR.
      user-run (System/getenv "XDG_RUNTIME_DIR")
      run (str (fs/create-dirs (fs/path tmp "run")))
      _ (fs/set-posix-file-permissions run "rwx------")
      ;; Kaj keeps its tabs under HOME and Tern its draft: the person's own stay out of this.
      home (str (fs/create-dirs (fs/path tmp "home")))
      kaj (or (not-empty (System/getenv "VARV_POPUP_KAJ")) (str (fs/which "kaj")))
      in-run (fn [& cmd]
               (into ["test-display" "--name" display "exec" "--"
                      "env" "-u" "KAJ_SOCKET" "-u" "KAJ_PROFILE" "-u" "XDG_STATE_HOME"
                      (str "HOME=" home) (str "TERN_VARV_SRC=" root "/projects/varv/src") (str "VARV_POPUP_KAJ=" kaj)
                      ;; segel's sockets then need their absolute paths.
                      (str "SEGEL_SOCKET=" (:socket v)) (str "XDG_RUNTIME_DIR=" run) (str "WAYLAND_DISPLAY=" (fs/path user-run (:wayland v)))
                      (str "SGTG2_SOCKET=" (fs/path user-run (str "segel-sgtg2-" (:wayland v) ".sock")))]
                     cmd))
      warm (apply p/process {:out :discard :err (str tmp "/warm.err")} (in-run (str root "/desktop/bin/varv-popup") "--warm"))
      results (atom [])
      replaced (atom [])
      loops (atom [warm])
      ;; The new loop is one thread, so while it says it waits it starts nothing.
      waits-on (fn [state] (wait-until #(str/includes? (slurp (str tmp "/warm2.err")) (str "it is " state))))
      ;; As make refresh does for a changed varv-popup: the old loop dies, a new one takes over.
      replace-loop! (fn []
                      ;; Only the loop, as refresh kills it: Kaj's server may be its child here.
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
            t0 (now)
            _ (ctl (list 'segel.main/unstash! id))
            at (when (wait-until shown) (now))
            ms (when at (- at t0))]
        (println (format "run %d: %s" i (if ms (format "shown in %.1f ms" ms) (if ready "never shown" "nothing stashed"))))
        (swap! results conj ms)
        ;; test-hygiene: ok, warm-loop treats popups open <1s as crashes
        (Thread/sleep 1200)
        (ctl (list 'segel.core/close! id))
        (wait-until #(nil? (shown)))))
    (wait-until #(= 1 (count (stashed))))
    (let [left (:id (first (stashed)))]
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
      (run! te/stop! @loops)
      ;; varv-popup's child is Kaj's client; the server is nobody's here.
      (let [pid (fs/path run "kaj" "kaj.pid")]
        (when (fs/exists? pid) (p/sh "kill" (str/trim (slurp (str pid))))))
      (nested/stop! v)
      ;; Stopping the display ends what left the popup's process tree, which would
      ;; still write to its runtime dir.
      (p/sh "test-display" "--name" display "stop")
      (fs/delete-tree tmp)))
  (let [ms @results
        median (when (every? some? ms) (nth (sort ms) (quot (count ms) 2)))]
    (doseq [[label ok] @replaced] (println (if ok "ok  " "FAIL") label))
    (when-not (and (= 3 (count @replaced)) (every? second @replaced)) (System/exit 1))
    (if (and median (<= median budget-ms))
      (println "OK: every warm popup showed, at the median within" budget-ms "ms:" (str/join " " (map #(format "%.1f" %) ms)))
      (do (println "FAIL: median over" budget-ms "ms, or a popup missing:" (pr-str ms)) (System/exit 1)))))
