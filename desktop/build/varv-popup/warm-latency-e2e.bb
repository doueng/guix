#!/usr/bin/env snabb
;; Cmd+I's latency budget: in a nested segel (SEGEL_BIN, else the installed
;; one) with this checkout's config, varv-popup --warm keeps a popup started
;; ahead, and Cmd+I's unstash must show it every time, at the median within
;; budget-ms, against Ghostty's ~300 ms cold start. The median, since one run on
;; a busy laptop can lose the CPU for longer than the budget; a slow path is slow
;; in every run. Each close must leave the next one stashed,
;; so the loop keeps working past its first popup. Each popup's Tern must run
;; from tmpfs: from disk, its dropped pages made keys wait for a busy one.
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
  (let [t0 (now)]
    (loop [] (or (f) (when (< (- (now) t0) te/patience-ms) (Thread/sleep 3) (recur))))))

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
      ;; Its own runtime directory: the user's --warm holds the lock in theirs.
      user-run (System/getenv "XDG_RUNTIME_DIR")
      run (str (fs/create-dirs (fs/path user-run display)))
      warm (p/process {:out :discard :err (str tmp "/warm.err")} "test-display" "--name" display "exec" "--"
                      ;; The Wayland socket then needs its absolute path.
                      "env" (str "SEGEL_SOCKET=" (:socket v)) (str "XDG_RUNTIME_DIR=" run) (str "WAYLAND_DISPLAY=" (fs/path user-run (:wayland v)))
                      (str root "/desktop/bin/varv-popup") "--warm")
      ;; The filesystem type of the Tern that varv-popup --warm runs now.
      tern-fs (fn []
                (some (fn [pid]
                        (let [exe (try (str (fs/read-link (str "/proc/" pid "/exe"))) (catch Exception _ ""))]
                          (when (str/includes? (fs/file-name exe) "tern")
                            (str/trim (:out (p/sh "stat" "-f" "-c" "%T" (str "/proc/" pid "/exe")))))))
                      ;; Throws when a process ends while it walks /proc.
                      (try (mapv #(.pid %) (iterator-seq (.iterator (.descendants (.toHandle (:proc warm))))))
                        (catch Exception _ nil))))
      results (atom [])
      fs-types (atom [])]
  (try
    (dotimes [i runs]
      (let [ready (wait-until #(= 1 (count (stashed))))
            id (:id (first (stashed)))
            _ (swap! fs-types conj (when id (wait-until tern-fs)))
            t0 (now)
            _ (ctl (list 'segel.main/unstash! id))
            at (when (wait-until shown) (now))
            ms (when at (- at t0))]
        (println (format "run %d: %s" i (if ms (format "shown in %.1f ms" ms) (if ready "never shown" "nothing stashed"))))
        (swap! results conj ms)
        (Thread/sleep 1200)
        (ctl (list 'segel.core/close! id))
        (wait-until #(nil? (shown)))))
    (finally
      (te/stop! warm)
      (nested/stop! v)
      ;; Stopping the display ends what left the popup's process tree, which would
      ;; still write to its runtime dir.
      (p/sh "test-display" "--name" display "stop")
      (fs/delete-tree run)))
  (let [ms @results
        median (when (every? some? ms) (nth (sort ms) (quot (count ms) 2)))]
    (when-not (every? #{"tmpfs"} @fs-types)
      (println "FAIL: a popup's Tern does not run from tmpfs:" (pr-str @fs-types))
      (System/exit 1))
    (if (and median (<= median budget-ms))
      (println "OK: every warm popup showed, at the median within" budget-ms "ms:" (str/join " " (map #(format "%.1f" %) ms)))
      (do (println "FAIL: median over" budget-ms "ms, or a popup missing:" (pr-str ms)) (System/exit 1)))))
