(ns brygga.external-test
  "Chrome panes in the windows mode (T240): which panes get no Ghostty window,
  the claims that name their windows, and that placement treats a claimed
  window as any pane's."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [brygga.external :as ext]
            [brygga.place :as place]))

(deftest own-window
  (testing "rex-chrome, whether Rex names it by argv0, its script or the launcher's path"
    (is (ext/own-window? {:fg {:name "bb" :argv0 "rex-chrome"}}))
    (is (ext/own-window? {:fg {:name "bb" :argv0 "bb" :script "/home/u/guix/desktop/bin/rex-chrome"}})))
  (testing "any other program, or none told yet"
    (is (not (ext/own-window? {:fg {:name "fish" :argv0 "fish"}})))
    (is (not (ext/own-window? {:fg {:name "bb" :argv0 "bb" :script "chrome-unified"}})))
    (is (not (ext/own-window? {})))))

(deftest undecided
  (is (ext/undecided? {}) "Rex has not told")
  (is (ext/undecided? {:fg {:name "bb" :argv0 "bb"}}) "the launcher, before it execs")
  (is (ext/undecided? {:fg {:name "env" :argv0 "/usr/bin/env"}}))
  (is (not (ext/undecided? {:fg {:name "bb" :argv0 "bb" :script "/x/jjui"}})))
  (is (not (ext/undecided? {:fg {:name "bb" :argv0 "rex-chrome"}})))
  (is (not (ext/undecided? {:fg {:name "fish" :argv0 "-fish"}}))))

(deftest split-want
  (is (= [["b1" "b4"] ["b2" "b3"]]
         (ext/split-want ["b1" "b2" "b3" "b4"] {"b2" "0xc"} #{"b3"}))
      "a claim or the program says so; order is kept"))

(deftest read-claims
  (let [dir (str (fs/create-temp-dir))
        me (.pid (java.lang.ProcessHandle/current))]
    (spit (str dir "/block:1.edn") (pr-str {:block "block:1" :pid me :window 7 :address "0xc"}))
    (spit (str dir "/block:2.edn") (pr-str {:block "block:2" :pid 999999999 :window 8 :address "0xd"}))
    (spit (str dir "/block:3.edn") (pr-str {:block "block:3" :pid me :window 9}))
    (spit (str dir "/junk.edn") "{")
    (is (= {"block:1" "0xc"} (ext/read-claims dir)) "only live claims with an address")
    (is (= {} (ext/read-claims (str dir "/none"))))
    (fs/delete-tree dir)))

(deftest placement
  (let [view {:active "w1" :windows [{:id "w1" :tiles [{:block "sh"} {:block "web"}]}
                                     {:id "w2" :tiles [{:block "web2"} {:block "sh2"}]}]}
        wins {"sh" "0x1" "web" "0xc" "web2" "0xd" "sh2" "0x2"}
        pl (place/placement view wins "web")]
    (is (= ["0x1" "0xd"] (:group pl)) "a Chrome pane first in its tab is that tab's member of the group")
    (is (= #{"0xc"} (:tiled pl)) "a Chrome pane of the shown tab tiles beside it")
    (is (= #{"0x2"} (:hidden pl)))
    (is (= "0xc" (:focus pl)) "focus follows Rex to the Chrome pane")))
