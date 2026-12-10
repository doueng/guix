#!/usr/bin/env snabb
;; Chrome's sandbox fontconfig must not offer the system profile's fonts/web/
;; files (docs/fonts.html). Copies a font into a throwaway fonts/web/ and a
;; fonts/truetype/ directory, then asks fc-list with and without
;; desktop/build/home/chrome-fonts.conf: the rule must drop the web/ copy only.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])
(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(def conf (str root "/desktop/build/home/chrome-fonts.conf"))

(defn some-font []
  (->> (str/split-lines (:out (p/sh "fc-list" "--format=%{file}\n" ":fontformat=TrueType")))
       (filter #(str/ends-with? % ".ttf"))
       first))

(defn listed [dir include?]
  (let [cfg (str dir "/fonts.conf")]
    (spit cfg (str "<?xml version=\"1.0\"?><fontconfig><dir>" dir "/fonts</dir>"
                   "<cachedir>" dir "/cache</cachedir>"
                   (when include? (str "<include>" conf "</include>")) "</fontconfig>"))
    (set (remove str/blank? (str/split-lines
                             (:out (p/sh {:extra-env {"FONTCONFIG_FILE" cfg}} "fc-list" "--format=%{file}\n")))))))

(def results
  (let [font (some-font)]
    (if-not font
      [[false "no TrueType font to copy"]]
      (let [d (str (fs/create-temp-dir {:prefix "chrome-fonts-"}))
            web (str d "/fonts/web/a.ttf") tt (str d "/fonts/truetype/a.ttf")]
        (doseq [f [web tt]] (fs/create-dirs (fs/parent f)) (fs/copy font f))
        (let [before (listed d false) after (listed d true)]
          (fs/delete-tree d)
          [[(= #{web tt} before) (str "without the rule fontconfig lists both copies " (sort before))]
           [(= #{tt} after) (str "with chrome-fonts.conf it lists only the truetype/ one " (sort after))]])))))

(doseq [[ok msg] results] (println (if ok "ok  " "FAIL") msg))
(System/exit (if (every? first results) 0 1))
