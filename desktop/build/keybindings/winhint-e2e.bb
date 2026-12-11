#!/usr/bin/env snabb
;; Cmd+F reaches inside Ghostty (T273), on the hidden test display: a Ghostty
;; window runs Tern as varv's frontend (TERN_VARV=router) on two files, beside
;; another Ghostty that has the focus. winhint --pick, which takes what the
;; overlay would, picks Tern's hidden file buffer, then varv's Router; each
;; time sway's focus must be on Tern's window and Tern's current buffer the
;; one picked. Tern, Rex and varv are its own: a temporary runtime, data and
;; state directory, and no Rex server.
;;   test-display --name winhint -- bb desktop/build/keybindings/winhint-e2e.bb
;; TERN_BIN picks the Tern (default: tern on PATH); it needs tern.control.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json]
         '[clojure.edn :as edn] '[clojure.string :as str])

(def here (str (fs/canonicalize (fs/path (fs/parent (fs/absolutize *file*)) ".." ".." ".."))))
(def tern (or (System/getenv "TERN_BIN") (some-> (fs/which "tern") str)))
(when-not (System/getenv "SWAYSOCK")
  (println "FAIL: run inside test-display: test-display --name winhint -- snabb" *file*) (System/exit 2))
(when-not tern (println "FAIL: no tern on PATH; set TERN_BIN") (System/exit 2))

(def work (str (fs/create-temp-dir {:prefix "winhint-e2e"})))
(def run-dir (str work "/run"))
(doseq [d [run-dir (str work "/data") (str work "/state") (str work "/config") (str work "/files")]] (fs/create-dirs d))
(def a-file (str work "/files/alpha-t273.txt"))
(def b-file (str work "/files/beta-t273.txt"))
(spit a-file "alpha\n")
(spit b-file "beta\n")

;; What winhint and Tern see: their own directories; sway's socket stays.
(def inner-env {"XDG_RUNTIME_DIR" run-dir "XDG_DATA_HOME" (str work "/data") "XDG_STATE_HOME" (str work "/state")
                "XDG_CONFIG_HOME" (str work "/config") "REX_SERVER" (str work "/no-rex.sock")})

(def failures (atom []))
(defn check [ok? what & [detail]]
  (println (if ok? "PASS" "FAIL") what (if detail (pr-str detail) ""))
  (when-not ok? (swap! failures conj what)))
(defn wait-for [ms pred]
  (loop [t 0] (or (try (pred) (catch Exception _ nil)) (when (< t ms) (Thread/sleep 100) (recur (+ t 100))))))

(defn sway-windows []
  (for [n (tree-seq map? #(concat (:nodes %) (:floating_nodes %))
                    (json/parse-string (:out (p/sh "swaymsg" "-t" "get_tree" "-r")) true))
        :when (:pid n)]
    n))
(defn focused-class [] (:app_id (first (filter :focused (sway-windows)))))

(def procs (atom []))
(defn ghostty! [class & cmd]
  (swap! procs conj (p/process (into ["ghostty" "--gtk-single-instance=false" "--config-default-files=false"
                                      "--window-decoration=false" (str "--class=" class) "-e"] cmd)
                               {:out :discard :err :discard})))

(defn tern-entry []
  (first (keep #(try (edn/read-string (slurp (str %))) (catch Exception _ nil)) (fs/glob run-dir "tern/*.edn"))))
(defn tern-call [req]
  (with-open [s (java.net.Socket. "127.0.0.1" (int (:control (tern-entry))))]
    (.setSoTimeout s 5000)
    (let [out (java.io.OutputStreamWriter. (.getOutputStream s) "UTF-8")
          in (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream s) "UTF-8"))]
      (.write out (str (pr-str req) "\n")) (.flush out)
      (edn/read-string (.readLine in)))))
(defn current-buffer []
  (:name (first (filter :current (:windows (tern-call {:op :list}))))))

(defn winhint [& args]
  (apply p/sh {:extra-env inner-env :dir here} "snabb" (str here "/desktop/bin/winhint") args))

(defn pick-and-check! [text class want what]
  (p/sh "swaymsg" "[app_id=\"dev.engstrand.WinhintOther\"] focus")
  (wait-for 3000 #(= "dev.engstrand.WinhintOther" (focused-class)))
  (let [r (winhint "--pick" text)]
    (check (zero? (:exit r)) (str what ": winhint --pick " text " succeeds") (str/trim (str (:out r) (:err r)))))
  (check (wait-for 3000 #(= class (focused-class))) (str what ": Tern's window has the focus") (focused-class))
  (check (wait-for 3000 #(= want (current-buffer))) (str what ": Tern shows it") (current-buffer)))

(try
  (ghostty! "dev.engstrand.WinhintTern" "env"
            (str "XDG_RUNTIME_DIR=" run-dir) (str "XDG_DATA_HOME=" (str work "/data")) (str "XDG_STATE_HOME=" (str work "/state"))
            (str "XDG_CONFIG_HOME=" (str work "/config")) "TERN_VARV=router" (str "TERN_VARV_SRC=" (or (System/getenv "VARV_CHECKOUT") (str (fs/home) "/projects/varv")) "/src")
            "TERN_LEADER=/dev/null" tern a-file b-file)
  (check (wait-for 20000 #(:pid (tern-entry))) "Tern starts and registers" (str (fs/glob run-dir "tern/*")))
  (when-not (:control (tern-entry))
    (println "FAIL: this Tern has no control port (tern.control, T273): make switch, or TERN_BIN=~/projects/tern/rel/tern")
    (throw (ex-info "no tern.control" {})))
  (check (wait-for 10000 #(= "*varv Router*" (current-buffer))) "Tern opens on varv's Router" (current-buffer))
  (ghostty! "dev.engstrand.WinhintOther" "sleep" "600")
  (check (wait-for 10000 #(= "dev.engstrand.WinhintOther" (focused-class))) "the other window has the focus")

  (let [{:keys [out]} (winhint "--list")
        listed (keep #(try (edn/read-string %) (catch Exception _ nil)) (str/split-lines out))
        titles (set (map (juxt :app :title) listed))]
    (check (contains? titles ["varv" "Router"]) "--list offers varv's Router" titles)
    (check (contains? titles ["varv" "Inbox"]) "--list offers varv's Inbox")
    (check (some #(and (= "Tern" (first %)) (str/includes? (second %) "alpha-t273.txt")) titles) "--list offers Tern's hidden file")
    (check (some :x listed) "the windows on screen get hints"))

  (pick-and-check! "alpha-t273.txt" "dev.engstrand.WinhintTern" a-file "a Tern buffer")
  (pick-and-check! "varv Router" "dev.engstrand.WinhintTern" "*varv Router*" "varv's Router")
  (catch Exception e (check false "the run" (ex-message e)))
  (finally
    (doseq [pr @procs] (p/destroy-tree pr))
    (fs/delete-tree work)))

(if (seq @failures)
  (do (println (count @failures) "failed") (System/exit 1))
  (println "winhint e2e: all pass"))
