#!/usr/bin/env snabb
;; Unit, ABI layout, BPF ELF verification, and CLI smoke tests for j313-sched.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(load-file (str (fs/parent (fs/canonicalize *file*)) "/built.clj"))

(def failures (atom 0))

(defn check [name ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") name (when (and detail (not ok)) (str " - " detail))))
  ok)

(j313-sched.built/build-all! :test? true)
(check "zig unit + C/Zig ABI layout tests pass" true)

(let [{:keys [daemon ctl]} (j313-sched.built/build-all! :test? false)]
  (check "j313-schedd binary built" (fs/exists? daemon))
  (check "j313-schedctl binary built" (fs/exists? ctl))

  (let [r (p/sh daemon "--dry-run")]
    (check "j313-schedd --dry-run loads embedded BPF ELF (full ops)"
           (and (zero? (:exit r)) (str/includes? (:err r) "dry-run ok") (str/includes? (:err r) "ops=j313_ops"))
           (str (:out r) (:err r))))

  (let [r (p/sh daemon "--partial" "--dry-run")]
    (check "j313-schedd --partial --dry-run loads embedded BPF ELF (partial ops)"
           (and (zero? (:exit r)) (str/includes? (:err r) "ops=j313_ops_partial"))
           (str (:out r) (:err r))))

  (let [r (p/sh ctl "abi-check")
        m (when (zero? (:exit r)) (edn/read-string (:out r)))]
    (check "j313-schedctl abi-check reports exact 64B cache-line maps and 16KiB page"
           (and (= 64 (:focus-bytes m))
                (= 64 (:policy-bytes m))
                (= 16384 (:page-size m)))
           (pr-str m)))

  (let [r (p/sh ctl "status" "--pin-dir" "/nonexistent-j313-dir")
        m (when (zero? (:exit r)) (edn/read-string (:out r)))]
    (check "j313-schedctl status degrades cleanly when maps are absent"
           (and (zero? (:exit r)) (map? m) (contains? m :state))
           (str (:out r) (:err r))))

  (let [r (p/sh ctl "status" "--json" "--pin-dir" "/nonexistent-j313-dir")]
    (check "j313-schedctl status --json emits valid JSON object"
           (and (zero? (:exit r))
                (str/starts-with? (str/trim (:out r)) "{")
                (str/ends-with? (str/trim (:out r)) "}"))
           (str (:out r) (:err r)))))

(when (pos? @failures)
  (binding [*out* *err*] (println (str @failures " failure(s)")))
  (System/exit 1))
