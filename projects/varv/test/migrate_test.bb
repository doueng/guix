#!/usr/bin/env snabb
;; desktop/build/varv/migrate.bb against a throwaway HOME and a stand-in herd:
;; a refusal before make home, plan, migrate, verify, a second migrate that
;; changes nothing, rollback, and a conflict that changes nothing.
;;   bb desktop/build/varv/test/migrate_test.bb
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def script (str (fs/path (fs/parent (fs/real-path *file*)) ".." "migrate.bb")))
(def failures (atom 0))
(defn check [label ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (if ok "PASS" "FAIL") label (if ok "" (pr-str detail)))
  ok)

(defn put! [path text] (fs/create-dirs (fs/parent path)) (spit path text))

(defn fake-home []
  (let [h (str (fs/create-temp-dir {:prefix "varv-migrate-test-"}))]
    (put! (str h "/.local/share/bbh/conversations/super-W1/transcript.jsonl") "{}")
    (put! (str h "/.local/share/bbh/conversations/router/repl.port") "1234")
    (put! (str h "/.local/share/bbh/super/workspaces/T1-1/README") "ws")
    (put! (str h "/.local/share/bbh/super/super.db") "db")
    (put! (str h "/.local/state/bbh/inbox.edn") "{}")
    (put! (str h "/.local/state/bbh/workflows/run-1/evidence/report.html") "<p>")
    (put! (str h "/.cache/bbh/fingerprints.edn") "{}")
    ;; the stand-in herd: logs each call; varv-* run once started
    (put! (str h "/herd") (str "#!/bin/sh\necho \"$@\" >> " h "/herd.log\n"
                               "case \"$1 $2\" in\n"
                               "  'status varv-super'|'status varv-host') grep -q \"start $2\" " h "/herd.log && echo 'It is running since now.';;\n"
                               "esac\nexit 0\n"))
    (fs/set-posix-file-permissions (str h "/herd") "rwxr-xr-x")
    h))

(defn run [h & args]
  (apply p/shell {:continue true :out :string :err :string
                  :extra-env {"HOME" h "HERD" (str h "/herd")
                              "XDG_DATA_HOME" "" "XDG_STATE_HOME" "" "XDG_CACHE_HOME" ""}}
         "bb" script args))

(let [h (fake-home)
      env-free (fn [r] (str (:out r) (:err r)))]
  (let [r (run h "migrate")]
    (check "migrate refuses before make home installs varv" (and (= 2 (:exit r)) (fs/directory? (str h "/.local/share/bbh"))
                                                                   (not (fs/exists? (str h "/.local/share/varv"))))
           (env-free r)))
  (put! (str h "/.local/bin/varv") "#!/bin/sh\n")
  (let [r (run h "plan")]
    (check "plan names each folder and changes nothing" (and (zero? (:exit r)) (str/includes? (:out r) "moves to")
                                                              (not (fs/exists? (str h "/.local/share/varv"))))
           (env-free r)))
  (let [r (run h "migrate")]
    (check "migrate exits 0" (zero? (:exit r)) (env-free r))
    (doseq [d [".local/share" ".local/state" ".cache"]]
      (check (str "~/" d "/varv is the real folder and bbh links to it")
             (and (fs/directory? (str h "/" d "/varv")) (not (fs/sym-link? (str h "/" d "/varv")))
                  (= "varv" (str (fs/read-link (str h "/" d "/bbh")))))))
    (check "an old absolute path still resolves" (= "ws" (slurp (str h "/.local/share/bbh/super/workspaces/T1-1/README"))))
    (check "the data is intact at the new path" (= "db" (slurp (str h "/.local/share/varv/super/super.db"))))
    (check "bbh was stopped before the move and varv started after"
           (= ["stop bbh-host" "stop bbh-super" "start varv-super" "start varv-host"]
              (str/split-lines (slurp (str h "/herd.log"))))
           (slurp (str h "/herd.log"))))
  (let [r (run h "verify")]
    (check "verify passes after migrate" (zero? (:exit r)) (env-free r)))
  (let [r (run h "migrate")]
    (check "a second migrate moves nothing" (and (zero? (:exit r)) (str/includes? (:out r) "already moved")) (env-free r)))
  (let [r (run h "rollback")]
    (check "rollback exits 0" (zero? (:exit r)) (env-free r))
    (doseq [d [".local/share" ".local/state" ".cache"]]
      (check (str "~/" d "/bbh is the real folder again")
             (and (fs/directory? (str h "/" d "/bbh")) (not (fs/sym-link? (str h "/" d "/bbh")))
                  (not (fs/exists? (str h "/" d "/varv"))))))
    (check "the data is back intact" (= "db" (slurp (str h "/.local/share/bbh/super/super.db"))))
    (check "rollback starts varv again on the bbh folders"
           (= ["stop varv-host" "stop varv-super" "start varv-super" "start varv-host"]
              (take-last 4 (str/split-lines (slurp (str h "/herd.log")))))
           (slurp (str h "/herd.log"))))
  ;; a non-empty varv beside a real bbh is a conflict: nothing moves
  (put! (str h "/.local/state/varv/stray.edn") "{}")
  (let [r (run h "migrate")]
    (check "a conflict stops migrate before it stops or moves anything"
           (and (= 2 (:exit r)) (fs/directory? (str h "/.local/share/bbh")) (not (fs/sym-link? (str h "/.local/share/bbh"))))
           (env-free r)))
  (fs/delete-tree h))

(println (if (zero? @failures) "migrate: all passed" (str "migrate: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
