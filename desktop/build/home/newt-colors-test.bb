#!/usr/bin/env bb
;; nmtui must open in the desktop's theme, not newt's blue and red (T295).
;; The theme is NEWT_COLORS in Home's session env
;; (modules/engstrand/features/dotfiles.scm), so cljsh, Rex and launchers all
;; inherit it. This checks the value's syntax, then runs nmtui in a pty with it
;; and fails when newt still paints a blue or red background.
;; --live instead takes the value from the installed Home
;; (~/.guix-home/setup-environment, or GUIX_HOME_DIR's, such as a make build
;; NAME=home result), as a fresh login does, and runs nmtui
;; through cljsh -c, as a Rex pane does.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])
(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(def live? (some #{"--live"} *command-line-args*))

(defn repo-value []
  (let [src (slurp (str root "/modules/engstrand/features/dotfiles.scm"))
        block (second (re-find #"(?s)\(\"NEWT_COLORS\"\s*\.\s*,\(string-join\s*'\((.*?)\)\s*\":\"\)\)" src))]
    (when block (str/join ":" (map second (re-seq #"\"([^\"]*)\"" block))))))

(defn live-value []
  (let [r (p/sh {:continue true :in ""} "env" "-i" (str "HOME=" (System/getenv "HOME"))
                (str "GUIX_HOME_DIR=" (or (System/getenv "GUIX_HOME_DIR") (str (System/getenv "HOME") "/.guix-home")))
                (str (fs/which "bash")) "-c"
                ". \"$GUIX_HOME_DIR/setup-environment\" >/dev/null 2>&1; printf %s \"$NEWT_COLORS\"")]
    (not-empty (:out r))))

(def elements #{"root" "border" "window" "shadow" "title" "button" "actbutton" "checkbox"
                "actcheckbox" "entry" "label" "listbox" "actlistbox" "textbox" "acttextbox"
                "helpline" "roottext" "emptyscale" "fullscale" "disentry" "compactbutton"
                "actsellistbox" "sellistbox"})
;; slang's names; newt silently drops anything else, such as lightcyan.
(def colours #{"black" "red" "green" "brown" "blue" "magenta" "cyan" "lightgray" "gray"
               "brightred" "brightgreen" "yellow" "brightblue" "brightmagenta" "brightcyan"
               "white" "default"})

(defn syntax-errors [v]
  (for [entry (str/split v #":")
        :let [[_ el fg bg] (re-matches #"([a-z]+)=([a-z0-9#]+),([a-z0-9#]+)" entry)]
        err (cond (nil? el) [(str "malformed entry " entry)]
                  :else (concat (when-not (elements el) [(str "unknown element " el)])
                                (for [c [fg bg] :when (not (or (colours c) (re-matches #"color\d+" c)))]
                                  (str "unknown colour " c " in " entry))))]
    err))

(defn nmtui-screen [v]
  (let [cmd (if live? "stty rows 24 cols 80; cljsh -c nmtui" "stty rows 24 cols 80; nmtui")
        env (-> (into {} (System/getenv)) (assoc "TERM" "xterm-256color") (dissoc "NEWT_COLORS" "NEWT_COLORS_FILE")
                (cond-> v (assoc "NEWT_COLORS" v)))]
    (:out (p/sh {:env env :in "" :continue true} "timeout" "-s" "KILL" "3" "script" "-qfec" cmd "/dev/null"))))

(def results
  (let [v (if live? (live-value) (repo-value))]
    (if-not v
      [[false (if live? "NEWT_COLORS is not in ~/.guix-home/setup-environment; run make home"
                  "NEWT_COLORS not found in dotfiles.scm")]]
      (let [errs (syntax-errors v)
            screen (nmtui-screen v)
            sgr (set (re-seq #"\e\[([0-9;]*)m" screen))
            bgs (set (mapcat #(re-seq #"\b4[0-7]\b" (second %)) sgr))]
        [[(empty? errs) (if (empty? errs) "NEWT_COLORS parses" (str/join "; " errs))]
         [(seq bgs) (str "nmtui drew a screen (backgrounds " (str/join "," (sort bgs)) ")")]
         [(not (or (bgs "44") (bgs "41"))) "nmtui paints no blue or red background (newt's default)"]]))))

(doseq [[ok msg] results] (println (if ok "ok  " "FAIL") msg))
(System/exit (if (every? first results) 0 1))
