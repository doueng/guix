(ns brain.folder-tags-test
  (:require [brain.chrome :as chrome]
            [brain.html :as html]
            [brain.props :as props]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def gen-own (gen/elements ["Clojure Stuff" "clj" "Important" "Bookmarks" "\u00c5r 2020"]))
(def gen-browser
  (gen/elements ["Bokm\u00e4rkesf\u00e4ltet" "Imported" "imported" "Bookmarks Bar" "Bookmarks bar"
                 "Other Bookmarks" "Other bookmarks" "Mobile Bookmarks"]))

(def gen-path
  "Folders from the root down, each marked true when the browser made it."
  (gen/vector (gen/one-of [(gen/tuple (gen/return false) gen-own) (gen/tuple (gen/return true) gen-browser)]) 0 5))

(defn- chrome-save [names]
  (first (chrome/saves {:roots {:bookmark_bar
                                {:children [(reduce (fn [node name] {:type "folder" :name name :children [node]})
                                                    {:type "url" :url "https://e.com/" :name "E"} (reverse names))]}}})))

(defn- html-save [names]
  (first (html/saves "safari" (str "<DL>" (str/join (map #(str "<DT><H3>" % "</H3><DL>") names))
                                  "<DT><A HREF=\"https://e.com/\">E</A>"
                                  (str/join (repeat (count names) "</DL>")) "</DL>"))))

(deftest browser-folders-are-not-tags
  (is (props/check
       "folders the browser made leave no tag, and every folder stays on the save" 200 [:mixed :only-browser]
       (prop/for-all [path gen-path]
         (let [names (map second path)
               own (map second (remove first path))]
           (when (and (seq own) (some first path)) (props/reached! :mixed))
           (when (and (empty? own) (seq path)) (props/reached! :only-browser))
           (every? (fn [save-of]
                     (and (= (:tags (save-of names)) (:tags (save-of own)))
                          (= (count own) (count (:tags (save-of names))))
                          (= (str/join "/" names) (:folder (save-of names)))))
                   [chrome-save html-save]))))))
