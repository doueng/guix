#!/usr/bin/env snabb
(require '[babashka.fs :as fs] '[clojure.string :as str])

(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(load-file (str root "/desktop/build/checks/affected.bb"))

(let [cache (str (fs/create-temp-dir {:prefix "affected-test-cache-"}))
      marker (str cache "/runs.txt")
      ok-cmd (str "echo run >> " marker)
      fail-cmd (str "echo fail >> " marker "; exit 1")
      rules [{:name "demo" :paths ["Makefile"] :checks [ok-cmd fail-cmd]}]
      files ["Makefile"]
      count-lines (fn [] (if (fs/exists? marker) (count (str/split-lines (slurp marker))) 0))]
  (try
    (with-redefs [c/cache-dir (fn [] (fs/path cache)) ; test-hygiene: ok, isolate temp cache dir and tracked-files boundary
                  c/tracked-files (fn [] files)]
      (let [s1 (command-stamp rules files ok-cmd)
            s2 (command-stamp rules files ok-cmd)
            s3 (command-stamp rules files fail-cmd)
            r1 (with-out-str (def f1 (run-checks! rules [ok-cmd] {:no-cache? false})))
            n1 (count-lines)
            r2 (with-out-str (def f2 (run-checks! rules [ok-cmd] {:no-cache? false})))
            n2 (count-lines)
            r3 (with-out-str (def f3 (run-checks! rules [ok-cmd] {:no-cache? true})))
            n3 (count-lines)
            _ (with-out-str (def ff1 (run-checks! rules [fail-cmd] {:no-cache? false})))
            _ (with-out-str (def ff2 (run-checks! rules [fail-cmd] {:no-cache? false})))
            n4 (count-lines)
            profile (str cache "/profile")
            install! (fn [gen]
                       (fs/create-dirs (str cache "/store/" gen))
                       (fs/delete-if-exists profile)
                       (fs/create-sym-link profile (str cache "/store/" gen))
                       (command-stamp rules files ok-cmd (str profile ":/no/such/dir")))
            checks [["a profile that got new packages changes the stamp key, and going back restores it"
                     (let [[a b a2] (mapv install! ["gen-1" "gen-2" "gen-1"])] (and (= a a2) (not= a b)))]
                    ["the key a run uses is the one for the real PATH"
                     (= s1 (command-stamp rules files ok-cmd (System/getenv "PATH")))]
                    ["same inputs yield the same stamp key; different commands differ"
                     (and (= s1 s2) (not= s1 s3))]
                    ["first run executes the command and records a stamp"
                     (and (empty? f1) (= 1 n1) (not (str/includes? r1 "(cached)")))]
                    ["second run hits the cache and skips execution"
                     (and (empty? f2) (= 1 n2) (str/includes? r2 "(cached)"))]
                    ["no-cache bypasses the stamp and runs the command again"
                     (and (empty? f3) (= 2 n3) (not (str/includes? r3 "(cached)")))]
                    ["failing commands are never cached"
                     (and (= [fail-cmd] ff1) (= [fail-cmd] ff2) (= 4 n4))]
                    ["external/live commands and :cache false rules are never cached"
                     (and (not (c/cacheable? rules "cd ${VARV_CHECKOUT:-$HOME/projects/varv} && snabb test"))
                          (not (c/cacheable? rules "snabb desktop/build/home/newt-colors-test.bb --live"))
                          (not (c/cacheable? [{:name "x" :cache false :checks ["echo hi"]}] "echo hi"))
                          (c/cacheable? rules ok-cmd))]]]
        (doseq [[label ok] checks] (println (if ok "ok  " "FAIL") label))
        (when-not (every? second checks) (System/exit 1))))
    (finally
      (fs/delete-tree cache))))
