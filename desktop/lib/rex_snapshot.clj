(ns rex-snapshot
  "Rex's saved sessions, which a stopped server keeps in
  STATE/servers/ID/snapshot/snapshot.db (SQLite) and the next server restores.
  A pane brygga opened records the shell it runs, as an absolute path, in its
  block's options; when that path no longer exists, Rex restores the pane with
  default options, a login shell in the home folder instead of the pane's own.

  migrate-shells! renames a shell a saved pane names after the program was
  renamed: cljsh became skal (T247), and Guix Home dropped bin/cljsh (T430). It
  rewrites only a snapshot no live server holds, since a running server keeps
  its own copy and saves over the file, so brygga.main/start-local! and
  rex-restart call it before they start a server."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def renamed
  "Old shell program name to the current one."
  {"cljsh" "skal"})

(defn state-dir []
  (str (fs/path (or (not-empty (System/getenv "XDG_STATE_HOME")) (str (fs/path (fs/home) ".local" "state"))) "rex")))

(defn- held?
  "Whether a live process holds the snapshot beside LOCK, the lock file Rex
  writes as {\"pid\": ..} while it runs (empty or gone when none does)."
  [lock]
  (let [pid (try (:pid (json/parse-string (slurp (str lock)) true)) (catch Exception _ nil))]
    (boolean (and (integer? pid) (fs/exists? (str "/proc/" pid))))))

(defn- sql
  "The UPDATE that points every saved shell path ending in /bin/OLD at
  /bin/NEW in the same folder, in session layouts and plain block options
  (an encrypted block, with options_cipher, is left alone)."
  [old new]
  (let [from (str "/bin/" old "\"") to (str "/bin/" new "\"")
        like (str "%\"shell\":\"%" from "%")]
    (str "update sessions set layout = replace(layout, '" from "', '" to "') where layout like '" like "';"
         "update blocks set options = cast(replace(cast(options as text), '" from "', '" to "') as blob)"
         " where coalesce(options_cipher, '') = '' and cast(options as text) like '" like "';"
         "select total_changes();")))

(defn migrate-shells!
  "Rewrite the shells of renamed (cljsh to skal) in every snapshot under
  STATE (default state-dir) that no live server holds. Returns
  [{:db path :changed n}] for each snapshot it changed; one sqlite3 could not
  open is {:db path :error msg}."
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
