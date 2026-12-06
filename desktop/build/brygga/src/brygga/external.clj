(ns brygga.external
  "Panes whose window is not a Ghostty window (T240): a pane running
  desktop/bin/rex-chrome owns a Chrome window and claims it in
  $XDG_RUNTIME_DIR/rex-chrome/BLOCK.edn ({:block :pid :window :address}). The
  windows hub opens no Ghostty window for such a pane and places, hides and
  focuses the claimed window instead, so it tiles, joins the tab's group and
  follows focus like any pane."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [brygga.names :as names]))

(def programs "What runs in a pane whose window is its own." (set (keys names/own-window)))

(defn claims-dir []
  (or (System/getenv "REX_CHROME_CLAIMS")
      (str (or (System/getenv "XDG_RUNTIME_DIR") (System/getProperty "java.io.tmpdir")) "/rex-chrome")))

(defn- alive? [pid] (boolean (some-> pid long (java.lang.ProcessHandle/of) (.orElse nil) (.isAlive))))

(defn read-claims
  "Block to window address, from the live claims in DIR."
  [dir]
  (if (fs/directory? dir)
    (into {} (for [f (fs/glob dir "*.edn")
                   :let [c (try (edn/read-string (slurp (str f))) (catch Exception _ nil))]
                   :when (and (map? c) (:block c) (:address c) (alive? (:pid c)))]
               [(:block c) (str (:address c))]))
    {}))

(defn own-window?
  "Whether INFO, what Rex told about a pane (brygga.model/pane-info), says it
  runs a program with a window of its own."
  [info]
  (let [fg (:fg info)]
    (boolean (some #(programs (some-> % str fs/file-name str (str/replace #"\.clj$" "")))
                   [(:argv0 fg) (:script fg) (:name fg)]))))

(defn undecided?
  "Whether INFO cannot say yet if the pane has a window of its own: Rex has
  not told its program, or it is a launcher on its way to one (rex-chrome
  starts as bb, the script unknown, and execs itself as rex-chrome)."
  [info]
  (let [fg (:fg info)
        prog (some-> (or (not-empty (:argv0 fg)) (:name fg)) str fs/file-name str)]
    (or (empty? fg) (and (#{"bb" "env"} prog) (nil? (:script fg))))))

(defn split-want
  "WANT, the panes to show, as [ghostty external]: the panes that get a
  Ghostty window, and those whose own window CLAIMS (block to address) or
  their program (OWN? of a block) says they have."
  [want claims own?]
  (let [ext? #(or (contains? claims %) (own? %))]
    [(vec (remove ext? want)) (vec (filter ext? want))]))
