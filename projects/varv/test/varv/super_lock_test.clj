(ns varv.super-lock-test
  "The controller's lock (T322): a dying holder is waited for, an answering one
  refused, a silent one stopped."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.super.lock :as lock]
            [clojure.test :refer [deftest is testing]]))

(def fast {:wait-ms 3000 :silent-ms 300 :grace-ms 2000 :poll-ms 50 :log (fn [_])})

(defn- holder-proc
  "A bb process that holds DIR's lock and sleeps."
  [dir]
  (let [f (str (fs/path dir "lock"))
        proc (p/process ["snabb" "-e" (str "(def ch (java.nio.channels.FileChannel/open (babashka.fs/path " (pr-str f) ") (into-array java.nio.file.OpenOption [java.nio.file.StandardOpenOption/CREATE java.nio.file.StandardOpenOption/WRITE]))) (.tryLock ch) (println :locked) (Thread/sleep 60000)")]
                        {:out :pipe})]
    (.readLine (java.io.BufferedReader. (java.io.InputStreamReader. (:out proc))))
    proc))

(deftest holder-in-locks-reads-proc-locks
  (is (= 7193 (lock/holder-in-locks "53: POSIX  ADVISORY  WRITE 7193 00:1b:16951201 0 EOF\n54: FLOCK  ADVISORY  WRITE 1 00:1b:16951201 0 EOF" "16951201")))
  (is (nil? (lock/holder-in-locks "53: POSIX  ADVISORY  WRITE 7193 00:1b:16951201 0 EOF" "1"))))

(deftest a-free-lock-is-taken-and-names-its-holder
  (let [dir (str (fs/create-temp-dir))
        ch (lock/acquire! dir fast)]
    (is (= (str (.pid (java.lang.ProcessHandle/current))) (slurp (str (fs/path dir "lock.pid")))))
    (.close ch)
    (fs/delete-tree dir)))

(deftest a-real-holder-is-found-in-proc-locks
  (let [dir (str (fs/create-temp-dir))
        proc (holder-proc dir)]
    (try (is (= (.pid (:proc proc)) (lock/holder dir)))
         (finally (p/destroy-tree proc) (fs/delete-tree dir)))))

(deftest an-answering-holder-is-refused
  (let [dir (str (fs/create-temp-dir))
        proc (holder-proc dir)
        stopped (atom nil)]
    (try
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already running.*answers"
                            (lock/acquire! dir (assoc fast :answers? (constantly true) :stop! (fn [pid _] (reset! stopped pid))))))
      (is (nil? @stopped))
      (is (.isAlive (:proc proc)))
      (finally (p/destroy-tree proc) (fs/delete-tree dir)))))

(deftest a-silent-controller-is-stopped-and-the-lock-taken
  (let [dir (str (fs/create-temp-dir))
        proc (holder-proc dir)]
    (try
      (let [ch (lock/acquire! dir (assoc fast :answers? (constantly false) :controller? (constantly true)))]
        (is (some? ch))
        ;; stop! may end with a SIGKILL it does not wait on, and the lock frees
        ;; before the JVM reaps the child, so wait for the exit, not isAlive.
        (is (.waitFor ^Process (:proc proc) 10 java.util.concurrent.TimeUnit/SECONDS)
            "the silent holder was stopped (it would otherwise sleep 60 s)")
        (.close ch))
      (finally (p/destroy-tree proc) (fs/delete-tree dir)))))

(deftest a-silent-process-that-is-not-a-controller-is-never-killed
  (let [dir (str (fs/create-temp-dir))
        proc (holder-proc dir)]
    (try
      (is (thrown? clojure.lang.ExceptionInfo
                   (lock/acquire! dir (assoc fast :wait-ms 800 :answers? (constantly false)))))
      (is (.isAlive (:proc proc)) "a bb -e holder is not varv super serve")
      (finally (p/destroy-tree proc) (fs/delete-tree dir)))))

(deftest a-dying-holder-is-waited-for
  (let [dir (str (fs/create-temp-dir))
        proc (holder-proc dir)]
    (try
      (future (Thread/sleep 400) (p/destroy-tree proc))
      (let [ch (lock/acquire! dir (assoc fast :answers? (constantly false) :controller? (constantly false)))]
        (is (some? ch) "taken once the holder exited, within wait-ms")
        (.close ch))
      (finally (p/destroy-tree proc) (fs/delete-tree dir)))))
