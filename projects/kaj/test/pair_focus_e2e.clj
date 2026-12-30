(ns pair-focus-e2e
  (:require [babashka.process :as p]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [segel.core :as core]
            [segel.main :as vm]))

(def hang-ms 120000)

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
    (pump-until! #(not (.isAlive (:proc pr))) hang-ms)
    (let [r @pr] (str/trim (str (:out r) (:err r))))))

(defn status [] (try (json/parse-string (ctl "status") true) (catch Exception _ nil)))
(defn settled! []
  (let [r (ctl "wait" (str hang-ms) "settled")]
    (assert (str/includes? r "\"ok\":true") (str "kaj settles: " r))))
(defn focused-tag [] (:tag (get (:windows @vm/wm) (:focused @vm/wm))))
(defn clip-tail [s] (subs s (max 0 (- (count s) 1500))))
(defn say [& xs] (apply println "  " xs) (flush))

(def kaj (p/process [kaj-bin "server"] {:extra-env env :out (str rt "/kaj.out") :err (str rt "/kaj.err")}))
(try
  (assert (pump-until! #(seq (:tabs (status))) hang-ms) "kaj starts with a tab")
  (let [owner (:id (first (:tabs (status))))
        b64 #(.encodeToString (java.util.Base64/getEncoder) (.getBytes ^String %))]
    (say "owner pane" owner "segel windows" (count (:windows @vm/wm)))
    (ctl "input" (str owner) (b64 (str "cd " home "/w && exec " tern-bin " b.txt\r")))
    (assert (pump-until! #(= "native_sgtg2" (:mode (first (:tabs (status))))) hang-ms) "tern starts")
    (ctl "input" (str owner) (b64 ":split\r"))
    (ctl "input" (str owner) (b64 ":e a.txt\r"))
    (ctl "input" (str owner) (b64 ":pair 8\r"))
    (assert (pump-until! #(pos? (or (:pair_id (first (:tabs (status)))) 0)) hang-ms) "the pair pane opens")
    (let [pair (:pair_id (first (:tabs (status))))]
      (settled!)
      (say "pair pane" pair)
      (say "segel windows" (pr-str (map :tag (vals (:windows @vm/wm)))))
      (ctl "pair.focus" (str pair))
      (assert (pump-until! #(= (str "kaj-pane-" pair) (focused-tag)) hang-ms) "the list takes the focus")
      (say "in the list, segel focuses" (focused-tag))
      (ctl "tab.new")
      (assert (pump-until! #(not (#{(str "kaj-pane-" owner) (str "kaj-pane-" pair)} (focused-tag))) hang-ms) "the new tab takes the focus")
      (settled!)
      (say "on the other tab, segel focuses" (focused-tag))
      (ctl "tab.select" "1")
      (settled!)
      (let [back (focused-tag)
            back-id (parse-long (str/replace (str back) "kaj-pane-" ""))]
        (say "back on the Inbox tab, segel focuses" back (cond (= back-id pair) "(the list's pane)"
                                                               (= back-id owner) "(the thread's pane)"
                                                               :else "(another tab's pane)"))
        (if-not (#{owner pair} back-id)
          (println "PAIR-FOCUS-E2E FAILED: focus stayed on" back "instead of pair" pair "status:" (ctl "status"))
          (do
            (ctl "input" (str back-id) (b64 "x:wa\r"))
            (pump-until! #(or (str/starts-with? (slurp (str home "/w/a.txt")) "hread") (str/starts-with? (slurp (str home "/w/b.txt")) "ist")) hang-ms)
            (let [landed (cond (str/starts-with? (slurp (str home "/w/b.txt")) "ist") :list
                               (str/starts-with? (slurp (str home "/w/a.txt")) "hread") :thread)]
              (say "the key went to Tern's" landed "window")
              (println (if (and (= back-id pair) (= :list landed)) "PAIR-FOCUS-E2E OK" "PAIR-FOCUS-E2E FAILED: focus came back to the thread pane, so the next key left the list")))))))
    (let [pair (:pair_id (first (:tabs (status))))]
      (doseq [[what pane] [["thread" owner] ["list" pair]]
              :let [tag (str "kaj-pane-" pane) n (:reloads (status))
                    next-bin (str rt "/kaj-" what)]]
        (fs/copy (fs/real-path (if (str/includes? kaj-bin "/") kaj-bin (fs/which kaj-bin))) next-bin)
        (fs/set-posix-file-permissions next-bin "rwxr-xr-x")
        (ctl "pair.focus" (str pane))
        (assert (pump-until! #(= tag (focused-tag)) hang-ms) (str "the " what " pane takes the focus"))
        (assert (pump-until! #(= (:pair_focus (first (:tabs (status)))) (if (= pane pair) pair 0)) hang-ms) "kaj knows the focus")
        (settled!)
        (let [pr (p/process [next-bin "reload"] {:extra-env env :out :string :err :string})]
          (pump-until! #(not (.isAlive (:proc pr))) hang-ms)
          (say (str/trim (str (:out @pr) (:err @pr)))))
        (assert (pump-until! #(some-> (:reloads (status)) (> n)) hang-ms) "kaj reloads")
        (settled!)
        (let [back (focused-tag) s (first (:tabs (status)))]
          (say "typing in the" what "pane, after kaj reload segel focuses" back "pair_focus" (:pair_focus s))
          (println (if (and (= tag back) (= (:pair_focus s) (if (= pane pair) pair 0)))
                     (str "RELOAD-FOCUS-E2E OK " what)
                     (str "RELOAD-FOCUS-E2E FAILED " what ": the keyboard moved to another pane"))))))
    (ctl "input" (str (:id (first (:tabs (status))))) (b64 ":qa!\r")))
  (catch Throwable e (println "PAIR-FOCUS-E2E FAILED:" (ex-message e)) (println (clip-tail (slurp (str rt "/kaj.err")))) (println "pane 1:" (ctl "read" "1")) (println "status:" (ctl "status")))
  (finally (p/destroy-tree kaj)
           (pump-until! #(not (.isAlive (:proc kaj))) hang-ms)
           (fs/delete-tree rt)))
