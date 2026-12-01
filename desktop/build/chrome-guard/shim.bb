#!/usr/bin/env bb
;; Stands in for hyprctl, pkill, killall, kill and flatpak while guard.bb runs
;; a suite (T263): each is a link to this script on the suite's PATH. A call
;; that would close the person's Chrome or a window in their Hyprland is
;; refused and logged; anything else runs the real program.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])
(load-file (str (fs/parent (fs/real-path *file*)) "/chrome_guard.clj"))

(def tool (str (fs/file-name (System/getProperty "babashka.file"))))
(def args (vec *command-line-args*))
(def real-path (or (System/getenv "CHROME_GUARD_PATH") "/run/current-system/profile/bin"))

(defn real [name]
  (or (some #(let [f (fs/path % name)] (when (and (fs/executable? f) (not (fs/directory? f))) (str f)))
            (str/split real-path #":"))
      (do (binding [*out* *err*] (println "chrome-guard: no" name "on" real-path)) (System/exit 127))))

(defn matched [argv]
  (set (keep parse-long (str/split-lines (:out (apply p/sh (real "pgrep") argv))))))

(def why
  (let [protected (chrome-guard/protected)]
    (case tool
      "hyprctl" (chrome-guard/hyprctl-verdict args (System/getenv "HYPRLAND_INSTANCE_SIGNATURE")
                                              (System/getenv "CHROME_GUARD_USER_HIS"))
      "pkill" (chrome-guard/match-verdict "pkill" args (matched (chrome-guard/pgrep-args args)) protected)
      "killall" (let [regex? (some #{"-r" "--regexp"} args)
                      names (remove #(str/starts-with? % "-") args)]
                  (chrome-guard/match-verdict "killall" args
                                              (set (mapcat #(matched (if regex? [%] ["-x" %])) names)) protected))
      "kill" (chrome-guard/kill-verdict args protected chrome-guard/pgid)
      "flatpak" (chrome-guard/flatpak-verdict args)
      nil)))

(when why
  (when-let [log (System/getenv "CHROME_GUARD_LOG")]
    (spit log (str (pr-str {:tool tool :args args :why why :dir (str (fs/cwd)) :at (str (java.time.Instant/now))}) "\n") :append true))
  (binding [*out* *err*] (println "chrome-guard: refused:" why))
  (System/exit 1))

;; exec, so a pkill -f whose pattern matches this script's argv cannot end it.
(apply p/exec (real tool) args)
