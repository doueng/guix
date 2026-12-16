(ns rex-snapshot
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def renamed {"cljsh" "skal"})

(defn state-dir []
  (str (fs/path (or (not-empty (System/getenv "XDG_STATE_HOME")) (str (fs/path (fs/home) ".local" "state"))) "rex")))

(defn- held? [lock]
  (let [pid (try (:pid (json/parse-string (slurp (str lock)) true)) (catch Exception _ nil))]
    (boolean (and (integer? pid) (fs/exists? (str "/proc/" pid))))))

(defn- sql [old new]
  (let [from (str "/bin/" old "\"") to (str "/bin/" new "\"")
        like (str "%\"shell\":\"%" from "%")]
    (str "update sessions set layout = replace(layout, '" from "', '" to "') where layout like '" like "';"
         "update blocks set options = cast(replace(cast(options as text), '" from "', '" to "') as blob)"
         " where coalesce(options_cipher, '') = '' and cast(options as text) like '" like "';"
         "select total_changes();")))

(defn migrate-shells!
  ([] (migrate-shells! (state-dir)))
  ([state]
   (vec
    (for [db (fs/glob state "servers/*/snapshot/snapshot.db")
          :let [lock (fs/path (fs/parent (fs/parent db)) "snapshot.lock")]
          :when (not (held? lock))
          [old new] renamed
          :let [{:keys [exit out err]} (try (p/sh {:continue true :in ""} "sqlite3" (str db) (sql old new))
                                            (catch Exception e {:exit 127 :err (ex-message e)}))
                n (some-> out str/trim not-empty parse-long)]
          :when (or (not (zero? exit)) (pos? (or n 0)))]
      (if (zero? exit)
        {:db (str db) :changed n}
        {:db (str db) :error (str/trim (str err))})))))
