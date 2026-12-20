#!/usr/bin/env snabb
;; Cmd+Y end to end: a nested segel on a test display with the repo's segel config, a scratch
;; `kaj server` (KAJ_BIN, or kaj on PATH) with its own runtime dir, socket and HOME, and a pane
;; that prints a path, a hash and a varv thread id (beside near misses that are not ids). Pressing
;; Cmd+Y must open segel's hint overlay on those tokens, and typing a label must put that token on
;; the nested display's clipboard; picking the thread id must also run `varv inbox goto` on it
;; (a stub varv on PATH records the call, so the person's Inbox is untouched).
;;   snabb desktop/build/keybindings/kaj-hints-e2e.bb [--shots DIR]
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[nested-segel :as nested])

(def shots (second (drop-while #(not= "--shots" %) *command-line-args*)))
(def kaj-bin (str (fs/canonicalize (or (System/getenv "KAJ_BIN") (str (fs/which "kaj"))))))
(def pid (.pid (java.lang.ProcessHandle/current)))
(def failures (atom 0))
(def path-token "/tmp/kaj-hints-e2e/alpha.txt")
(def hash-token "deadbeef4242")
(def thread-token "T635")
(def near-misses "ABT463 T12x T1_2") ; not ids: glued to a word on one side

(defn check [name ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") name (when (and detail (not ok)) (str " - " detail))))
  ok)

(defn wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 200) (recur (+ t 200))))))

(let [tmp (str (fs/create-temp-dir {:prefix "kaj-hints-e2e-"}))
      display (str "kaj-hints-e2e-" pid)
      home (str tmp "/home")
      _ (fs/create-dirs (str home "/.local/bin"))
      _ (fs/create-sym-link (str home "/.local/bin/kaj-hints") (str root "/desktop/bin/kaj-hints"))
      kaj-sock (str tmp "/kaj.sock")
      varv-log (str tmp "/varv-calls")
      _ (fs/create-dirs (str tmp "/bin"))
      _ (spit (str tmp "/bin/varv") (str "#!/bin/sh\necho \"$*\" >> " varv-log "\n"))
      _ (fs/set-posix-file-permissions (str tmp "/bin/varv") "rwxr-xr-x")
      path (str tmp "/bin:" (fs/parent kaj-bin) ":" (System/getenv "PATH"))
      _ (p/sh "test-display" "--name" display "--size" "1600x1000" "start")
      v (nested/start! tmp display (str root "/desktop/configs/segel")
                       {"HOME" home "SEGEL_NO_AUTOSTART" "1" "PATH" path "KAJ_SOCKET" kaj-sock
                        "KEYLOG_FILE" "/dev/null" "SEGEL_SOCKET" (str tmp "/segel/segel.sock")})
      rt (or (System/getenv "XDG_RUNTIME_DIR") "/tmp")
      wl (str rt "/" (:wayland v))
      run-env {"WAYLAND_DISPLAY" wl "SEGEL_SOCKET" (:socket v) "PATH" path "KAJ_SOCKET" kaj-sock
               "SGTG2_SOCKET" (str rt "/segel-sgtg2-" (:wayland v) ".sock")
               "XDG_RUNTIME_DIR" (str tmp "/run") "HOME" home "KAJ_SHELL" "/bin/sh" "KAJ_FOCUS" "1"}
      _ (fs/create-dirs (str tmp "/run"))
      run (fn [& args]
            (apply p/sh {:continue true}
                   (concat ["test-display" "--name" display "exec" "--" "env"]
                           (for [[k val] run-env] (str k "=" val))
                           args)))
      kaj (p/process (concat ["test-display" "--name" display "exec" "--" "env"]
                             (for [[k val] run-env] (str k "=" val))
                             [kaj-bin "server"])
                     {:out (str tmp "/kaj.log") :err (str tmp "/kaj.log")})
      kaj-ctl (fn [& args] (let [r (apply run kaj-bin "ctl" args)] (try (json/parse-string (:out r) true) (catch Exception _ (:out r)))))
      shot! (fn [nm] (when shots (fs/create-dirs shots) (run "grim" (str (fs/absolutize shots) "/" nm ".png"))))
      ctl (fn [form] (nested/ctl v form))]
  (try
    (check "kaj server starts" (wait-for 10000 #(:ok (kaj-ctl "status"))) (slurp (str tmp "/kaj.log")))
    (let [pane (or (some-> (kaj-ctl "status") :tabs first :id)
                   (do (kaj-ctl "tab.new") (wait-for 5000 #(some-> (kaj-ctl "status") :tabs first :id))))]
      (check "kaj has a pane" pane)
      (check "the pane is a segel window"
             (wait-for 10000 #(seq (filter (fn [c] (= (str "kaj-pane-" pane) (:tag c)))
                                          (json/parse-string (str (ctl [:hyprctl "clients"])) true))))
             (ctl [:hyprctl "clients"]))
      (kaj-ctl "input" (str pane) (.encodeToString (java.util.Base64/getEncoder)
                                                   (.getBytes (str "clear; echo see " path-token " and " hash-token " in [" thread-token "], not " near-misses "\n") "UTF-8")))
      (check "kaj finds the path, the hash and the thread id, and none of the near misses"
             (wait-for 5000 #(= #{path-token hash-token thread-token} (set (map :text (:hints (kaj-ctl "hints" (str pane)))))))
             (kaj-ctl "hints" (str pane)))
      (let [bind (ctl '(some #(when (= "SUPER+Y" (:chord %)) (:label %)) (:bindings @segel.main/keyreg)))]
        (check "Cmd+Y is bound to copy by hint" (= "Copy visible text by hint" bind) (pr-str bind)))
      ;; Cmd+Y as the keyboard sends it: Super (mod 8) held, evdev key 21 (Y) down and up.
      (ctl '(segel.core/inject-key! 8 21 true))
      (ctl '(segel.core/inject-key! 8 21 false))
      (let [targets (wait-for 10000 #(not-empty (nested/hints v)))
            c (first (filter #(= (str "kaj-pane-" pane) (:tag %)) (json/parse-string (str (ctl [:hyprctl "clients"])) true)))
            [wx wy] (:at c) [ww wh] (:size c)]
        (check "Cmd+Y opens segel's hints over the pane's three tokens" (= 3 (count targets))
               (let [r (run (str root "/desktop/bin/kaj-hints") "--list")] (str (:out r) (:err r))))
        (check "the labels sit inside the pane window"
               (and (seq targets) (every? #(and (<= wx (:x %) (+ wx ww)) (<= wy (:y %) (+ wy wh))) targets))
               (pr-str {:window c :targets targets}))
        (shot! "hints-open")
        (let [ordered (sort-by :x targets)
              hash-label (:label (second ordered))]
          (nested/type! v hash-label)
          (check "typing a label closes the hints" (and hash-label (wait-for 5000 #(empty? (nested/hints v)))))
          (check "the picked hash is on the clipboard"
                 (wait-for 5000 #(= hash-token (str/trim (:out (run "wl-paste" "--no-newline")))))
                 (pr-str (run "wl-paste" "--no-newline")))
          (shot! "after-pick")
          (check "picking the hash does not open the Inbox" (not (fs/exists? varv-log))))
        (ctl '(segel.core/inject-key! 8 21 true))
        (ctl '(segel.core/inject-key! 8 21 false))
        (let [again (wait-for 10000 #(not-empty (nested/hints v)))
              thread-label (:label (last (sort-by :x again)))]
          (shot! "hints-again")
          (nested/type! v thread-label)
          (check "the picked thread id is on the clipboard"
                 (wait-for 5000 #(= thread-token (str/trim (:out (run "wl-paste" "--no-newline")))))
                 (pr-str (run "wl-paste" "--no-newline")))
          (check "picking the thread id opens it in the Inbox (varv inbox goto)"
                 (wait-for 5000 #(= [(str "inbox goto " thread-token)] (str/split-lines (slurp varv-log))))
                 (when (fs/exists? varv-log) (slurp varv-log)))
          (shot! "after-thread-pick"))))
    (catch Exception e (check "the run" false (ex-message e)))
    (finally
      (p/destroy-tree kaj)
      (nested/stop! v)
      (p/sh "test-display" "--name" display "stop")
      (fs/delete-tree tmp)))
  (if (pos? @failures)
    (do (println @failures "failed") (System/exit 1))
    (println "kaj-hints e2e: all pass")))
