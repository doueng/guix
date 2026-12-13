#!/usr/bin/env snabb
;; The system's core handler (%core-handler, modules/engstrand/system/asahi.scm,
;; T458), built, then run as the kernel would with its directory and free-space
;; floor swapped for a temp dir and 1 byte (a copy; the store file is untouched).
;;
;;   snabb desktop/build/disk-prune/core-handler-test.bb [HANDLER [FLOOR]]
;;
;; HANDLER defaults to a guix build of it; FLOOR, when given, checks the drop.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])
(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(def store-handler
  (or (first *command-line-args*)
      (-> (p/shell {:dir root :out :string} (str (fs/home) "/.config/guix/current/bin/guix") "build" "-L" "modules"
                   "-e" "(@@ (engstrand system asahi) %core-handler)")
          :out str/split-lines last str/trim)))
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
(doseq [i (range 3 10)] (Thread/sleep 1100) (dump! i "18446744073709551615" "p" "core-bytes"))
(check "after 8 dumps it keeps the newest five" (= (map #(str "core.p." % ".1700000000") (range 5 10)) (cores)))
(fs/delete-tree tmp)
(if (pos? @failures) (System/exit 1) (println "all passed"))
