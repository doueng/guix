(ns brygga.start-local-test
  "brygga.main/start-local!'s reading of a failed rex server start (T225): the
  server holding the saved sessions, and whether it is one to stop."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.test :refer [deftest is]]
            [brygga.main :as main]))

(def ^:private err-tail
  ", so this server can neither restore nor save them. Stop that server, or let it finish stopping, then start this one again (lock file %s): snapshot is in use by another process")

(defn- lock! [dir pid since]
  (let [f (str dir "/snapshot.lock")]
    (spit f (str "{\"v\":1,\"host\":\"h\",\"pid\":" pid ",\"since\":\"" since "\",\"build\":\"x\"}"))
    (str "Error: starting Rex server: another Rex server (pid " pid ") is still using the saved sessions after 8s"
         (format err-tail f))))

(deftest the-holder-comes-from-the-lock-file-the-error-names
  (let [d (str (fs/create-temp-dir))]
    (try
      (is (= {:pid 3416 :since "2026-11-26T22:51:46Z" :lock (str d "/snapshot.lock")}
             (main/lock-holder (lock! d 3416 "2026-11-26T22:51:46Z"))))
      (is (nil? (main/lock-holder "Error: no such socket")) "another failure names no holder")
      (finally (fs/delete-tree d)))))

(deftest only-a-live-rex-server-run-past-its-start-is-stopped
  (let [d (str (fs/create-temp-dir))
        rex (str d "/rex")
        _ (fs/create-sym-link rex (fs/which "sh"))
        ;; A process whose argv reads "…/rex -c 'sleep 30; :' server run"; the
        ;; second command keeps sh from exec'ing sleep in its place.
        srv (p/process [rex "-c" "sleep 30; :" "server" "run"])
        pid (.pid ^Process (:proc srv))
        now (System/currentTimeMillis)
        ago #(str (java.time.Instant/ofEpochMilli (- now %)))]
    (try
      (Thread/sleep 200)
      (is (main/orphan? {:pid pid :since (ago 600000)} now) "a server from ten minutes ago")
      (is (not (main/orphan? {:pid pid :since (ago 2000)} now)) "one that took the lock 2 s ago is starting")
      (is (not (main/orphan? {:pid (.pid (java.lang.ProcessHandle/current)) :since (ago 600000)} now)) "not a rex server")
      (is (not (main/orphan? {:pid 999999999 :since (ago 600000)} now)) "gone")
      (is (not (main/orphan? {:pid pid :since "garbled"} now)))
      (finally (p/destroy-tree srv) (fs/delete-tree d)))))
