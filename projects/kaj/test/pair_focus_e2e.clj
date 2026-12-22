(ns pair-focus-e2e
  "T639: coming back to a Tern pair's tab focuses the pane that had the keyboard.
  Run inside `segel --headless-eval` (check.sh step 4): a real headless segel, an
  isolated Kaj daemon on it, and a Tern pair (top window a.txt in Tern's own
  Kaj pane, bottom window b.txt in the pair's pane), as the Inbox's thread over
  its list. Focus the bottom pane, go to another tab, come back with
  tab.select (what Cmd+E's mux-tab does), and ask segel which window has the
  focus. Then type a key where segel's focus is and see which of Tern's windows
  it lands in. Prints PAIR-FOCUS-E2E OK, or FAILED with what went wrong.
  KAJ_BIN and TERN_BIN pick the binaries (kaj and tern on PATH by default)."
  (:require [babashka.process :as p]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [segel.core :as core]
            [segel.main :as vm]))

(defn pump-until! [pred ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (doseq [ev (core/step! 5)] (vm/handle-event! ev))
      (or (pred) (if (< (System/currentTimeMillis) deadline) (recur) false)))))

(def rt (str (fs/create-temp-dir {:prefix "t639-"})))
(def home (str rt "/home"))
(def krt (str rt "/krt"))
(doseq [d [home krt (str home "/w")]] (fs/create-dirs d))
(spit (str home "/w/a.txt") "thread 1\nthread 2\n")
(spit (str home "/w/b.txt") "list 1\nlist 2\nlist 3\n")
(def kaj-bin (or (System/getenv "KAJ_BIN") "kaj"))
(def tern-bin (or (System/getenv "TERN_BIN") "tern"))
(def env {"WAYLAND_DISPLAY" (core/socket-name) "SEGEL_SOCKET" (core/ipc-path)
          "HOME" home "KAJ_SOCKET" (str (System/getenv "XDG_RUNTIME_DIR") "/kaj/kaj.sock")
          "KAJ_SHELL" "/bin/sh" "SHELL" "/bin/sh" "TERN_LEADER" "/dev/null"
          "XDG_CONFIG_HOME" (str home "/.config") "XDG_STATE_HOME" (str home "/.state")})

(defn ctl [& args]
  (let [pr (p/process (into [kaj-bin "ctl"] args) {:extra-env env :out :string :err :string})]
    (pump-until! #(not (.isAlive (:proc pr))) 5000)
    (let [r @pr] (str/trim (str (:out r) (:err r))))))

(defn status [] (try (json/parse-string (ctl "status") true) (catch Exception _ nil)))
(defn focused-tag [] (:tag (get (:windows @vm/wm) (:focused @vm/wm))))
(defn clip-tail [s] (subs s (max 0 (- (count s) 1500))))
(defn say [& xs] (apply println "  " xs) (flush))

(def kaj (p/process [kaj-bin "server"] {:extra-env env :out (str rt "/kaj.out") :err (str rt "/kaj.err")}))
(try
  (assert (pump-until! #(seq (:tabs (status))) 8000) "kaj starts with a tab")
  (let [owner (:id (first (:tabs (status))))
        b64 #(.encodeToString (java.util.Base64/getEncoder) (.getBytes ^String %))]
    (say "owner pane" owner "segel windows" (count (:windows @vm/wm)))
    (ctl "input" (str owner) (b64 (str "cd " home "/w && exec " tern-bin " b.txt\r")))
    (assert (pump-until! #(= "tern" (:title (first (:tabs (status))))) 15000) "tern starts")
    (pump-until! (constantly false) 1500)
    (ctl "input" (str owner) (b64 ":split\r"))
    ;; :split puts the new window on top: a.txt there, b.txt (the list) under it.
    (ctl "input" (str owner) (b64 ":e a.txt\r"))
    (ctl "input" (str owner) (b64 ":pair 8\r"))
    (assert (pump-until! #(pos? (or (:pair_id (first (:tabs (status)))) 0)) 15000) "the pair pane opens")
    (let [pair (:pair_id (first (:tabs (status))))]
      (pump-until! #(pos? (count (filter (fn [[_ w]] (= (:tag w) (str "kaj-pane-" pair))) (:windows @vm/wm)))) 5000)
      (say "pair pane" pair)
      (say "segel windows" (pr-str (map :tag (vals (:windows @vm/wm)))))
      ;; The person is in the list: focus the bottom pane, as Tern's C-j does.
      (ctl "pair.focus" (str pair))
      (pump-until! #(= (str "kaj-pane-" pair) (focused-tag)) 3000)
      (say "in the list, segel focuses" (focused-tag))
      ;; Away to another tab and back, as Cmd+E (mux-tab 2 -> kaj ctl tab.select) does.
      (ctl "tab.new")
      (pump-until! #(= 2 (count (:tabs (status)))) 5000)
      (pump-until! #(not (#{(str "kaj-pane-" owner) (str "kaj-pane-" pair)} (focused-tag))) 3000)
      (say "on the other tab, segel focuses" (focused-tag))
      (ctl "tab.select" "1")
      (pump-until! #(#{(str "kaj-pane-" owner) (str "kaj-pane-" pair)} (focused-tag)) 3000)
      (pump-until! (constantly false) 500)
      (let [back (focused-tag)
            back-id (parse-long (str/replace (str back) "kaj-pane-" ""))]
        (say "back on the Inbox tab, segel focuses" back (if (= back-id pair) "(the list's pane)" "(the thread's pane)"))
        ;; k: one key typed where segel's focus is. An insert marks the window it lands in.
        (ctl "input" (str back-id) (b64 "Ik\u001b"))
        (pump-until! (constantly false) 400)
        (ctl "input" (str back-id) (b64 ":wa\r"))
        (pump-until! #(or (str/starts-with? (slurp (str home "/w/a.txt")) "k") (str/starts-with? (slurp (str home "/w/b.txt")) "k")) 5000)
        (let [landed (cond (str/starts-with? (slurp (str home "/w/b.txt")) "k") :list
                           (str/starts-with? (slurp (str home "/w/a.txt")) "k") :thread)]
          (say "the key went to Tern's" landed "window")
          (println (if (and (= back-id pair) (= :list landed)) "PAIR-FOCUS-E2E OK" "PAIR-FOCUS-E2E FAILED: focus came back to the thread pane, so the next key left the list")))))
    ;; kaj reload (make switch runs it) makes every window anew; the pane
    ;; that had the keyboard has it again, whichever of the two it was.
    (let [pair (:pair_id (first (:tabs (status))))]
      (doseq [[what pane] [["thread" owner] ["list" pair]]
              :let [tag (str "kaj-pane-" pane) n (:reloads (status))
                    ;; A reload onto the running build does nothing: each goes to a new copy.
                    next-bin (str rt "/kaj-" what)]]
        (fs/copy (fs/real-path (if (str/includes? kaj-bin "/") kaj-bin (fs/which kaj-bin))) next-bin)
        (fs/set-posix-file-permissions next-bin "rwxr-xr-x")
        (ctl "pair.focus" (str pane))
        (assert (pump-until! #(= tag (focused-tag)) 3000) (str "the " what " pane takes the focus"))
        (pump-until! (constantly false) 300)
        (let [pr (p/process [next-bin "reload"] {:extra-env env :out :string :err :string})]
          (pump-until! #(not (.isAlive (:proc pr))) 10000)
          (say (str/trim (str (:out @pr) (:err @pr)))))
        (assert (pump-until! #(some-> (:reloads (status)) (> n)) 8000) "kaj reloads")
        (pump-until! (constantly false) 2500)
        (let [back (focused-tag) s (first (:tabs (status)))]
          (say "typing in the" what "pane, after kaj reload segel focuses" back "pair_focus" (:pair_focus s))
          (println (if (and (= tag back) (= (:pair_focus s) (if (= pane pair) pair 0)))
                     (str "RELOAD-FOCUS-E2E OK " what)
                     (str "RELOAD-FOCUS-E2E FAILED " what ": the keyboard moved to another pane"))))))
    (ctl "input" (str (:id (first (:tabs (status))))) (b64 ":qa!\r")))
  (catch Throwable e (println "PAIR-FOCUS-E2E FAILED:" (ex-message e)) (println (clip-tail (slurp (str rt "/kaj.err")))) (println "pane 1:" (ctl "read" "1")) (println "status:" (ctl "status")))
  (finally (p/destroy-tree kaj)
           ;; Kaj writes its checkpoint as it exits: wait, then remove the scratch dir.
           (pump-until! #(not (.isAlive (:proc kaj))) 5000)
           (fs/delete-tree rt)))
