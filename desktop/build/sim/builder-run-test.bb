#!/usr/bin/env snabb
(ns sim.builder-run-test
  "builder-run holds varv's heavy slot exactly while the suite runs on this
  laptop: never for a remote run, always for --local and for the fallback when the
  builder refuses, and not a second time inside a held slot. The real script runs
  over scratch jj repos with real flock(1) locks; ssh and zig are stubs on PATH.
  The state space is small, so every case is checked instead of a sample."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]))

(def ^:private script
  (str (fs/path (fs/parent (fs/real-path *file*)) "../../bin/builder-run")))

(def ^:private varv
  (or (System/getenv "VARV_CHECKOUT")
      (let [mono (fs/path (fs/parent (fs/real-path *file*)) "../../../projects/varv")]
        (when (fs/directory? mono) (str (fs/normalize mono))))
      (str (fs/home) "/projects/varv")))

(defn- stub! [f & lines]
  (spit (str f) (str/join "\n" (cons "#!/bin/sh" lines)))
  (fs/set-posix-file-permissions f "rwx------"))

(defn- world!
  "A home with the segel suite's three repos, and ssh and zig stubs. Each stub
  logs whether the slot's lock was taken while it ran."
  []
  (let [tmp (str (fs/create-temp-dir {:prefix "builder-run-test"}))
        lock-state "$(flock -n \"$VARV_HEAVY_LOCK\" true && echo free || echo taken)"]
    (fs/create-dirs (str tmp "/bin"))
    (doseq [r ["segel" "virke" "snabb"] :let [d (str tmp "/projects/" r)]]
      (fs/create-dirs d)
      (spit (str d "/f") r)
      (p/shell {:dir d :out :string :err :string :extra-env {"HOME" tmp}} "jj" "git" "init"))
    (stub! (str tmp "/bin/ssh") "cat >/dev/null"
           (str "case \"$*\" in *'bash -s') echo \"remote " lock-state "\" >> \"$RUNS\"; exit \"$REMOTE_EXIT\";; esac"))
    (stub! (str tmp "/bin/zig") (str "echo \"local " lock-state "\" >> \"$RUNS\"") "exit \"$LOCAL_EXIT\"")
    tmp))

(defn- expected
  "The model: the runs, each with the slot's state meanwhile, and the exit status."
  [{:keys [local? remote-exit local-exit slot]}]
  (let [outside (if (= :free slot) "free" "taken")
        remote (when-not local? [(str "remote " outside)])]
    (cond (and (not local?) (not= 75 remote-exit)) {:runs remote :exit remote-exit}
          (= :other slot) {:runs (vec remote) :exit 75}
          :else {:runs (conj (vec remote) "local taken") :exit local-exit})))

(defn- run-case
  "SLOT is :free, :other (another process holds it) or :mine (this command
  already runs inside it)."
  [tmp {:keys [local? remote-exit local-exit slot]}]
  (let [lock (str tmp "/heavy.lock")
        runs (str tmp "/runs")
        _ (spit runs "")
        cmd (cond->> (cond-> ["snabb" script "sim-test" "segel" "--seeds" "1"] local? (conj "--local"))
              (not= :free slot) (into ["flock" lock])
              true (into ["env" "-u" "BBH_HEAVY_SLOT" (if (= :mine slot) "VARV_HEAVY_SLOT=1" "--unset=VARV_HEAVY_SLOT")]))
        r (apply p/shell {:out :string :err :string :continue true
                          :extra-env {"HOME" tmp "PATH" (str tmp "/bin:" (System/getenv "PATH"))
                                      "VARV_CHECKOUT" varv "RUNS" runs "OBS_DIR" (str tmp "/obs")
                                      "REMOTE_EXIT" (str remote-exit) "LOCAL_EXIT" (str local-exit)
                                      "VARV_HEAVY_LOCK" lock "VARV_HEAVY_TIMEOUT_S" "0"
                                      "VARV_HEAVY_SECOND_MIN_MB" "999999999"
                                      "VARV_HEAVY_CGROUP_REQUESTS" (str tmp "/none")}}
                 cmd)]
    {:runs (vec (remove str/blank? (str/split-lines (slurp runs)))) :exit (:exit r) :err (:err r)}))

(deftest slot-held-exactly-while-the-suite-runs-here
  (let [tmp (world!)]
    (try
      (doseq [c (concat (for [remote-exit [0 1 75] slot [:free :other :mine] local-exit (if (= 75 remote-exit) [0 1] [0])]
                          {:local? false :remote-exit remote-exit :local-exit local-exit :slot slot})
                        (for [slot [:free :other :mine] local-exit [0 1 75]]
                          {:local? true :remote-exit 0 :local-exit local-exit :slot slot}))
              :let [got (run-case tmp c)]]
        (is (= (expected c) (dissoc got :err)) (str (pr-str c) "\n" (:err got))))
      (finally (fs/delete-tree tmp)))))

(let [{:keys [fail error]} (run-tests 'sim.builder-run-test)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
