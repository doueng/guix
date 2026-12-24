#!/usr/bin/env snabb
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen] '[clojure.test.check.properties :as prop])
(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(defn built [script]
  (-> (p/shell {:dir root :out :string} (str (fs/home) "/.config/guix/current/bin/guix") "build" "-L" "modules"
               "-e" (str "(@@ (engstrand system asahi) " script ")"))
      :out str/split-lines last str/trim))
(def store-handler (or (first *command-line-args*) (built "%core-handler")))
(def tmp (str (fs/create-temp-dir {:prefix "core-handler-test"})))
(def dir (str tmp "/cores"))
(def h (str tmp "/handler"))
(spit h (-> (slurp store-handler) (str/replace "/var/lib/cores" dir) (str/replace "20000000000" (or (second *command-line-args*) "1"))))
(fs/set-posix-file-permissions h "rwxr-xr-x")
(def uid (str/trim (:out (p/sh "id" "-u"))))
(defn dump! [pid limit comm in]
  (p/shell {:in in :out :string :err :string :continue true} h (str pid) uid limit "1700000000" comm))
(defn cores [] (sort (map (comp str fs/file-name) (fs/glob dir "core.*"))))
(def zeros (java.io.ByteArrayInputStream. (byte-array (* 3 1024 1024))))
(dump! 1 "0" "quiet" "x")
(def failures (atom 0))
(defn check [what ok?] (println (if ok? "ok  " "FAIL") what) (when-not ok? (swap! failures inc)))
(check "a soft limit of 0 writes nothing" (empty? (cores)))
(dump! 2 "18446744073709551615" "my prog/x" zeros)
(when (second *command-line-args*)
  (check "under the free-space floor nothing is written, and dropped.log says so"
         (and (empty? (cores)) (str/includes? (slurp (str dir "/dropped.log")) "dropped core of pid 2 (my prog/x)")))
  (fs/delete-tree tmp)
  (System/exit @failures))
(let [f (str dir "/core.my_prog_x.2.1700000000")]
  (check "a dump lands in the bounded dir, its name sanitized" (= ["core.my_prog_x.2.1700000000"] (cores)))
  (check "it is written whole and sparse" (and (= (* 3 1024 1024) (fs/size f))
                                               (< (parse-long (re-find #"^\d+" (:out (p/sh "du" "-B1" f)))) 1048576)))
  (check "only its owner reads it" (= "rw-------" (fs/posix->str (fs/posix-file-permissions f)))))
;; The handler keeps the newest by mtime, so each dump is dated before the next.
(defn date! [pid]
  (doseq [f (fs/glob dir (str "core.*." pid ".*"))]
    (fs/set-last-modified-time f (java.nio.file.attribute.FileTime/fromMillis (* pid 1000000)))))
(date! 2)
(doseq [i (range 3 10)] (dump! i "18446744073709551615" "p" "core-bytes") (date! i))
(check "after 8 dumps it keeps the newest five" (= (map #(str "core.p." % ".1700000000") (range 5 10)) (cores)))
(spit (str dir "/core.emptied.1.1") "")
(dump! 10 "18446744073709551615" "p" "core-bytes")
(check "an emptied core takes no real core's place" (= 5 (count (remove #(str/includes? % "emptied") (cores)))))

(let [pdir (str tmp "/prune")
      script (str tmp "/prune.sh")
      reached (atom #{})
      hour 3600000
      week (* 7 24)
      core (gen/hash-map :hours (gen/one-of [(gen/elements [0 2 (dec week) (inc week)]) (gen/choose 0 400)])
                         :empty? gen/boolean :core? (gen/frequency [[5 (gen/return true)] [1 (gen/return false)]]))
      goes? (fn [{:keys [hours empty? core?]}] (and core? (or (> hours week) (and empty? (> hours 1)))))
      file (fn [i {:keys [core?]}] (str pdir "/" (if core? "core." "dropped.") i))
      p (prop/for-all [cs (gen/vector (gen/such-that #(not (#{1 week} (:hours %))) core) 0 8)]
          (fs/delete-tree pdir)
          (fs/create-dirs pdir)
          (doseq [[i {:keys [hours empty?] :as c}] (map-indexed vector cs)]
            (spit (file i c) (if empty? "" "x"))
            (fs/set-last-modified-time (file i c) (java.nio.file.attribute.FileTime/fromMillis
                                                   (- (System/currentTimeMillis) (* hours hour)))))
          (p/shell script)
          (swap! reached into (map (juxt goes? :empty? :core?) cs))
          (= (set (keep-indexed #(when-not (goes? %2) (file %1 %2)) cs)) (set (map str (fs/list-dir pdir)))))]
  (spit script (str/replace (slurp (built "%core-prune")) "/var/lib/cores" pdir))
  (fs/set-posix-file-permissions script "rwxr-xr-x")
  (let [r (tc/quick-check 100 p :seed (or (some-> (System/getenv "PROP_SEED") parse-long) (System/currentTimeMillis)))]
    (check "core-prune deletes exactly cores over a week old, and emptied ones after an hour" (:pass? r))
    (when-not (:pass? r) (prn (select-keys r [:seed :shrunk])))
    (check "it reached full and emptied cores, deleted and kept"
           (every? @reached [[true true true] [true false true] [false true true] [false false true] [false false false]]))))
(fs/delete-tree tmp)
(if (pos? @failures) (System/exit 1) (println "all passed"))
