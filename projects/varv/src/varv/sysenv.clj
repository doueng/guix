(ns varv.sysenv
  "The process environment as varv reads it. Code reads variables through
  `getenv`, and child processes start from `(getenv)`, so a test can replace
  this one function and run hermetically under any session's variables.

  bbh is varv's old name. For one cycle a VARV_ variable (or TERN_VARV)
  that is unset falls back to its BBH_ name, and `app-dir` finds the old bbh
  folders until the stopped migration (desktop/build/varv/migrate.bb) moves
  them."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]))

(defn- old-name [k]
  (when (and (string? k) (str/includes? k "VARV"))
    (str/replace k "VARV" "BBH")))

(defn getenv
  ([] (into {} (System/getenv)))
  ([k] (or (System/getenv k)
           (some-> (old-name k) System/getenv))))

(defn app-dir
  "BASE/varv, or BASE/bbh while only that exists (before the migration)."
  [base]
  (let [new (io/file (str base) "varv")
        old (io/file (str base) "bbh")]
    (str (if (and (not (.exists new)) (.exists old)) old new))))
