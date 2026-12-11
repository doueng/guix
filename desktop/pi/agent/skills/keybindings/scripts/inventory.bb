(ns inventory (:require [babashka.fs :as fs] [clojure.string :as str]))
(def root (or (first *command-line-args*) "."))
(defn path [& parts] (str/join "/" (cons root parts)))
(defn
 numbered
 [file]
 (map-indexed
  (fn [i line] [(inc i) line])
  (str/split-lines (slurp file))))
(defn
 emit!
 [layer chord action source line]
 (println (str/join "\t" [layer chord action (str source ":" line)])))
(defn roder!
  "Each app layer's remaps in remap.edn, which roder applies."
  []
  (let [file (path "desktop/configs/keybindings/remap.edn")
        remap (clojure.edn/read-string (slurp file))]
    (doseq [[layer keys] (:layers remap) [k action] keys]
      (emit! (str "roder " (name layer)) (name k) (pr-str action) "keybindings/remap.edn" ""))))
(defn
 ghostty!
 []
 (doseq
  [[ln l]
   (numbered (path "desktop/configs/ghostty/config"))
   :let
   [m (re-matches #"\s*keybind\s*=\s*([^=]+)=(.+)" l)]
   :when
   m]
  (emit!
   "ghostty"
   (str/trim (nth m 1))
   (str/trim (nth m 2))
   "ghostty/config"
   ln)))
(println (str/join "\t" ["layer" "chord" "action" "source"]))
(defn
 varv-terminal!
 []
 (doseq
  [[ln l] (numbered (str (or (System/getenv "VARV_CHECKOUT") (str (fs/home) "/projects/varv")) "/src/varv/main.clj"))]
  (when
   (re-find #"Signal\. \"INT\"" l)
   (emit!
    "varv terminal"
    "C-c"
    "interrupt the running turn"
    "main.clj"
    ln))
  (when
   (re-find #"catch UserInterruptException" l)
   (emit!
    "varv terminal"
    "C-c at prompt"
    "clear the line"
    "main.clj"
    ln))
  (when
   (re-find #"catch EndOfFileException" l)
   (emit! "varv terminal" "C-d" "quit" "main.clj" ln))
  (when
   (re-find #"\"/quit\"" l)
   (emit! "varv terminal" "/quit" "quit" "main.clj" ln))))
(def leader-contexts
  {:desktop ["Cmd+Space" "keyleader through segel"]
   :rex ["Alt+Space" "brygga's command engine reads leader.edn at start"]
   :idea ["Space" "IntelliJ actions the palette offers"]})

(defn leader-action [context b]
  (or (when-let [d (:nav b)] (str "focus " d ", falls through to the next layer"))
      (case context
        :desktop (or (some->> (:desktop-command b) (str/join " "))
                     (if (keyword? (:desktop b)) (name (:desktop b)) (pr-str (:desktop b))))
        :rex (let [r (:rex b)] (if (keyword? r) (str (namespace r) "/" (name r)) (pr-str r)))
        (get b context))))

(defn leader! []
  (load-file (path "desktop/bin/keyleader"))
  (let [file (path "desktop/configs/keybindings/leader.edn")
        grammar ((resolve 'keyleader/validate!) (clojure.edn/read-string (slurp file)))
        in-context (resolve 'keyleader/in-context)
        line-of (fn [b] (some (fn [[ln l]] (when (str/includes? l (str ":keys " (pr-str (:keys b)))) ln))
                              (numbered file)))]
    (doseq [[context [entry owner]] leader-contexts
            b (in-context grammar context)]
      (emit! (str "leader " (name context))
             (str "SPC " (str/join " " (:keys b)))
             (str "after " entry ": " (leader-action context b) "; applied by " owner)
             "keybindings/leader.edn"
             (line-of b)))))

(defn vimium! []
  (doseq [[ln line] (numbered (path "desktop/configs/vimium/keybindings.txt"))]
    (when-let [[_ chord action] (re-matches #"map\s+(\S+)\s+(.+)" line)]
      (emit! "vimium" chord action "vimium/keybindings.txt" ln))))

(doseq [f [roder! ghostty! varv-terminal! vimium! leader!]] (f))
