#!/usr/bin/env snabb
;; Runs the real fontconfig over the packages and rules we ship: which file each
;; family resolves to, and whether anything DejaVu could draw is now tofu.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])
(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(def conf (str root "/desktop/build/home/fonts.conf"))

(defn out [& args]
  (let [{:keys [exit out err]} (apply p/sh args)]
    (when-not (zero? exit) (throw (ex-info (str (str/join " " args) " failed") {:err err})))
    (str/trim out)))

(defn guix-build [& args]
  (str/split-lines (apply out {:dir root} "guix" "build" args)))

(defn with-config
  "An environment where fontconfig's own defaults load our file as the user's,
  as they do after a switch, over font-dirs."
  [dir font-dirs include?]
  (let [home (str dir "/" (random-uuid)) cfg (str home "/fontconfig/fonts.conf")]
    (fs/create-dirs (fs/parent cfg))
    (spit cfg (str "<?xml version=\"1.0\"?><fontconfig>"
                   (apply str (for [d font-dirs] (str "<dir>" d "</dir>")))
                   (when include? (str "<include>" conf "</include>")) "</fontconfig>"))
    {:extra-env {"XDG_CONFIG_HOME" home "XDG_DATA_HOME" home "XDG_DATA_DIRS" home
                 "XDG_CACHE_HOME" (str dir "/cache")}}))

(defn files [env]
  (set (remove str/blank? (str/split-lines (out env "fc-list" "--format=%{file}\n")))))

(defn codepoints [env]
  (into #{}
        (mapcat (fn [r] (let [[a b] (map #(Long/parseLong % 16) (str/split r #"-"))] (range a (inc (or b a))))))
        (remove str/blank? (str/split (out env "fc-list" "--format=%{charset} ") #"\s+"))))

;; Private-use code points mean something only in the font that defines them;
;; variation selectors and U+206A-206F have no shape of their own, and Unicode
;; assigns no character to the five holes in the Hebrew presentation forms.
(defn drawable? [cp]
  (not (or (<= 0xE000 cp 0xF8FF) (<= 0xFE00 cp 0xFE0F) (<= 0x206A cp 0x206F)
           (#{0xFB37 0xFB3D 0xFB3F 0xFB42 0xFB45} cp))))

(def families ["monospace" "sans-serif" "serif" "sans" "system-ui" "ui-monospace" "ui-sans-serif" "ui-serif"
               "cursive" "fantasy" "DejaVu Sans Mono" "DejaVu Sans" "DejaVu Serif"])

(def results
  (let [tmp (str (fs/create-temp-dir {:prefix "fonts-"}))
        manifest (str tmp "/fonts.scm")]
    (try
      (spit manifest "(use-modules (engstrand packages fonts) (guix profiles)) (packages->manifest %desktop-fonts)")
      (let [ours (map #(str % "/share/fonts") (guix-build "-L" "modules" "-m" manifest))
            dejavu (str (first (guix-build "font-dejavu")) "/share/fonts")
            before (with-config tmp [dejavu] false)
            ;; Only the flatpak's fontconfig reads woff2, so stand in a TrueType file for it.
            planted (str tmp "/fonts/web/a.ttf")
            _ (do (fs/create-dirs (fs/parent planted))
                  (fs/copy (str (first (fs/glob dejavu "**/DejaVuSans.ttf"))) planted))
            dirs (conj ours dejavu (str tmp "/fonts"))
            raw (with-config tmp dirs false)
            env (with-config tmp dirs true)
            rejected (remove (files env) (files raw))
            missing (remove (codepoints env) (filter drawable? (codepoints before)))]
        (doall
         (concat
          [[(and (some #(str/includes? % "/DejaVu") rejected) (some #{planted} rejected)
                 (every? #(re-find #"/DejaVu|/fonts/web/" %) rejected))
            (str "fonts.conf rejects DejaVu and fonts/web/, and nothing else (" (count rejected) " files)")]
           [(empty? missing)
            (str "every character DejaVu draws has a font (" (count (filter drawable? (codepoints before))) "), missing: "
                 (str/join " " (map #(format "U+%04X" %) (take 20 (sort missing)))))]]
          (for [f families :let [got (out env "fc-match" "--format=%{family[0]}" f)]]
            [(= "JetBrains Mono" got) (str f " -> " got)])
          (for [[f want] {"math" "Noto Sans Math" "emoji" "Noto Color Emoji" "monospace:charset=65e5" "WenQuanYi Micro Hei Mono"
                          "monospace:charset=28ff" "JuliaMono" "monospace:charset=e0b0" "JetBrains Mono" "monospace:charset=f120" "Symbols Nerd Font Mono"}
                :let [got (out env "fc-match" "--format=%{family[0]}" f)]]
            [(= want got) (str f " -> " got)]))))
      (finally (fs/delete-tree tmp)))))

(doseq [[ok msg] results] (println (if ok "ok  " "FAIL") msg))
(System/exit (if (every? first results) 0 1))
