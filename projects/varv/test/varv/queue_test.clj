(ns varv.queue-test
  "varv queue: reading the heavy-job slot's holder and waiters from the
  kernel's lock table, naming their Workers, and the table it prints."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.heavy :as heavy]
            [varv.hermetic :as hermetic]
            [varv.queue :as queue]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]))

(use-fixtures :once hermetic/fixture)

(defn- wait-for [pred ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (cond (pred) true
                   (> (System/currentTimeMillis) end) false
                   :else (do (Thread/sleep 20) (recur))))))

(deftest the-lock-table-gives-the-holder-and-the-waiters-in-order
  (let [locks (str "1: FLOCK  ADVISORY  WRITE 2063 00:1b:24546535 0 EOF\n"
                   "1: -> FLOCK  ADVISORY  WRITE 1675 00:1b:24546535 0 EOF\n"
                   "1:  -> FLOCK  ADVISORY  WRITE 1271 00:1b:24546535 0 EOF\n"
                   "2: POSIX  ADVISORY  WRITE 23314 00:1b:24546535 0 EOF\n"
                   "3: FLOCK  ADVISORY  WRITE 999 00:1b:124546535 0 EOF\n")]
    (is (= {:holder 2063 :waiters [1675 1271]} (heavy/lock-queue locks "24546535")))
    (is (= {:holder nil :waiters []} (heavy/lock-queue locks "1")))))

(deftest only-established-connections-to-the-builder-count-as-offloads
  (let [tcp (str "  sl  local_address rem_address   st\n"
                 "   0: 6440A8C0:D2F0 0A40A864:08AE 01 00000000:00000000\n"
                 "   1: 6440A8C0:D2F2 0A40A864:08AE 06 00000000:00000000\n"
                 "   2: 6440A8C0:D2F4 0A40A864:01BB 01 00000000:00000000\n")]
    (is (= 1 (queue/offload-sessions tcp)))))

(deftest builder-status-reads-load-and-failures
  (is (= {:load "0.07" :disk "14 GiB"}
         (queue/builder-status "guix-builder\n  normalized load: 0.07\n  free disk space: 14 GiB\nexit: 0\n")))
  (is (= "sudo: a password is required"
         (:error (queue/builder-status "sudo: a password is required\nexit: 1\n")))))

(deftest an-unresolvable-builder-name-is-flagged
  (is (= "b.ts.net" (queue/builder-host "(list (build-machine (name \"b.ts.net\") (port 2222)))")))
  (is (= queue/builder-host-default (queue/builder-host nil)))
  (is (= {:state "NoState" :health "You are logged out."}
         (queue/tailscale-state "{\"BackendState\":\"NoState\",\"Health\":[\"You are logged out.\"]}")))
  (is (nil? (queue/name-warning {:host "b" :resolves? true :tailscale {:state "Running"}})))
  (is (re-find #"network's resolver" (queue/name-warning {:host "b" :resolves? false :dns :network :tailscale {}})))
  (let [s {:now 0 :waiters [] :jobs [] :guix [] :machine {}
           :builder {:name {:host "b.ts.net" :resolves? false
                            :tailscale {:state "NoState" :health "logged out"}}}}]
    (is (re-find #"(?m)^  ! b.ts.net does not resolve, so offload fails; tailscale NoState: logged out$"
                 (queue/render s)))))

(deftest the-slot-holder-and-its-waiters-are-named-by-worker
  (let [dir (fs/create-temp-dir)
        lock (str (fs/path dir "heavy.lock"))
        port #(str (fs/path dir % "repl.port"))
        run (fn [cmd worker]
              (p/process {:out :string :err :string :extra-env {"VARV_PORT_FILE" (port (str "super-" worker)) "VARV_JOB" ""}}
                         "bash" "-c" (heavy/wrap cmd :who worker :lock lock :timeout-s 10 :meminfo "/nonexistent/meminfo")))
        holder (run "sleep 3" "W1")]
    (try
      (is (wait-for #(fs/exists? (heavy/holder-file lock)) 3000))
      (let [w2 (run "true" "W2")
            _ (Thread/sleep 300)
            w3 (run "true" "W3")]
        (try
          (Thread/sleep 300)
          (let [s (with-redefs [heavy/lock-file (constantly lock)] (queue/snapshot :builder? false))
                text (queue/render s)]
            (is (= "W1" (get-in s [:holder :worker])))
            (is (= "sleep 3" (get-in s [:holder :cmd])))
            (is (= ["W2" "W3"] (mapv :worker (:waiters s))))
            (is (re-find #"HEAVY SLOT  held" text))
            (is (re-find #"WAITING  2" text))
            (is (re-find #"(?m)^  1 +- W2 " text))
            (is (re-find #"(?m)^  2 +- W3 " text)))
          (finally @w2 @w3)))
      (finally @holder))
    (let [s (with-redefs [heavy/lock-file (constantly lock)] (queue/snapshot :builder? false))]
      (is (nil? (:holder s)))
      (is (re-find #"HEAVY SLOT  free" (queue/render s))))))
