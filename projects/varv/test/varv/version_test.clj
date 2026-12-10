(ns varv.version-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.hermetic :as hermetic]
            [varv.version :as version]
            [clojure.edn :as edn]
            [clojure.test :refer [deftest is use-fixtures]]))

(use-fixtures :once hermetic/fixture)

(defn- wait-for [pred ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop [] (cond (pred) true
                   (> (System/currentTimeMillis) deadline) false
                   :else (do (Thread/sleep 10) (recur))))))

(deftest super-serve-records-its-version-and-exits-when-its-directory-goes
  (let [data-home (str (fs/create-temp-dir {:prefix "varv-serve"}))
        proc (p/process {:out :string :err :string :dir (str (fs/path version/root))
                         :extra-env {"XDG_DATA_HOME" data-home "VARV_SUPER_FOLLOW_MS" "100" "VARV_SUPER_TOKEN" ""
                                     "VARV_EMACS_SERVER" "varv-test-none"}}
                        "snabb" "-cp" "src" "-m" "varv.main" "super" "serve")
        record (fs/path data-home "varv" "versions" "controller.edn")]
    (try
      (is (wait-for #(fs/exists? record) 20000))
      (is (= {:name "controller" :version (version/fingerprint) :pid (.pid (:proc proc))}
             (select-keys (edn/read-string (slurp (str record))) [:name :version :pid])))
      (fs/delete-tree (fs/path data-home "varv" "super"))
      (is (wait-for #(not (p/alive? proc)) 10000))
      (finally (p/destroy-tree proc)))))
