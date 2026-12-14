(ns chrome-table-test
  "palette.edn's :chrome table (T441) against what runs its rows: each row has
  one way to run, every :api action is one ext-reload do and the helper know,
  and every key a :chord or :type row sends is in segel's key table."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing run-tests]]))

(def rows (:chrome (edn/read-string (slurp "desktop/configs/keybindings/palette.edn"))))

(defn source-def
  "The value of (def NAME ...) in the Clojure file PATH, read, not run."
  [path nm]
  (let [forms (binding [*read-eval* false]
                (read-string (str "[" (str/replace (slurp path) #"^#!.*" "") "]")))]
    (some #(when (and (seq? %) (= 'def (first %)) (= nm (second %))) (last %)) forms)))

(def ext-reload-actions
  "ext-reload's chrome-actions set."
  (source-def "desktop/bin/ext-reload" 'chrome-actions))

(def helper-actions
  "The actions the helper's chromeAction switch handles."
  (let [js (slurp "desktop/build/chrome/ext-reload/reloader/bg.js")]
    (into (set (map second (re-seq #"case '([a-z-]+)'" js)))
          (map second (re-seq #"action === '([a-z-]+)'" js)))))

(def segel-keys
  "segel's key names (segel.keys/keycodes and mod-bits), read from its source:
  the segel checkout beside this one, else the installed package's."
  (let [src (or (System/getenv "SEGEL_KEYS")
                (str (System/getenv "HOME") "/projects/segel/src/clj/segel/keys.clj"))
        table (partial source-def src)]
    {:keys (set (keys (table 'keycodes))) :mods (set (keys (table 'mod-bits)))
     :chars (into (set (vals (table 'keycode->char))) (vals (table 'shifted-char)))}))

(def key-names {"=" "EQUAL" "-" "MINUS" "ESC" "ESCAPE" "DEL" "DELETE"})

(defn chord-ok? [chord]
  (let [parts (map #(let [k (str/upper-case %)] (get key-names k k)) (str/split chord #"\+(?=.)"))]
    (and (every? (:mods segel-keys) (butlast parts)) ((:keys segel-keys) (last parts)))))

(defn char-ok? [c]
  (let [s (str c)] (or ((:chars segel-keys) s) ((:chars segel-keys) (str/lower-case s)))))

(deftest each-row-runs-one-way
  (doseq [r rows]
    (is (string? (:label r)))
    (is (= 1 (count (select-keys r [:url :api :chord :type :bin]))) (pr-str r)))
  (is (apply distinct? (map :label rows)) "labels are unique, so a fuzzy pick is unambiguous"))

(deftest api-rows-name-actions-the-helper-runs
  (is (seq ext-reload-actions))
  (doseq [a (keep :api rows)]
    (is (contains? ext-reload-actions a) (str a " is not in ext-reload's chrome-actions"))
    (is (contains? helper-actions a) (str a " is not handled in the helper's bg.js")))
  (is (= (set ext-reload-actions) (set (filter ext-reload-actions helper-actions)))
      "ext-reload accepts only what the helper runs"))

(deftest url-rows-open-pages
  (doseq [u (keep :url rows)]
    (is (re-matches #"(chrome://|https://)\S+" u) u)))

(deftest bin-rows-run-programs-in-desktop-bin
  (doseq [[prog :as bin] (keep :bin rows)]
    (is (and (vector? bin) (every? string? bin)) (pr-str bin))
    (is (.canExecute (java.io.File. (str "desktop/bin/" prog))) (str prog " is not an executable in desktop/bin"))))

(deftest key-rows-send-keys-segel-knows
  (doseq [r rows :when (or (:chord r) (:type r))
          step (cond (:type r) [{:text (:type r)}] (string? (:chord r)) [(:chord r)] :else (:chord r))]
    (cond (string? step) (is (chord-ok? step) (str (:label r) ": " step))
          (:text step) (is (every? char-ok? (:text step)) (str (:label r) ": " (:text step)))
          :else (is (pos-int? (:wait step)) (str (:label r) ": " (pr-str step))))))

(deftest the-menu-actions-are-there
  (testing "the actions the person asked for (o7569), by a word each label has"
    (let [labels (str/lower-case (str/join "\n" (map :label rows)))]
      (doseq [w ["bookmark manager" "bookmark this tab" "bookmark all tabs" "history" "downloads"
                 "devtools: inspect element" "devtools: console" "devtools: network" "view page source"
                 "find in page" "print" "save page" "zoom in" "zoom out" "zoom reset" "full screen"
                 "new incognito window" "reopen closed tab" "task manager" "clear browsing data" "settings"
                 "extensions" "passwords" "cast" "translate" "side panel" "vertical tabs"]]
        (is (str/includes? labels w) w)))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
