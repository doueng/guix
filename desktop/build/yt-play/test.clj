(ns yt-play-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing run-tests]]))

(load-file "desktop/bin/yt-play")
(alias 'y 'yt-play)

(deftest sections
  (is (= "https://www.youtube.com/feed/history" (y/section-url "history")))
  (is (= "https://www.youtube.com/" (y/section-url "home")))
  (is (= "https://www.youtube.com/" (y/section-url "recommendations")))
  (is (= "https://www.youtube.com/playlist?list=WL" (y/section-url "watch-later")))
  (is (= "https://www.youtube.com/feed/subscriptions" (y/section-url "https://www.youtube.com/feed/subscriptions")))
  (is (nil? (y/section-url "unknown")))
  (is (nil? (y/section-url "https://evil.example/")))
  (testing "pick-page-target prefers a YouTube page over extensions and service workers"
    (let [ts [{:type "service_worker" :targetId "sw" :url "chrome-extension://abc/bg.js"}
              {:type "page" :targetId "ext" :url "chrome-extension://abc/ui.html"}
              {:type "page" :targetId "other" :url "https://example.com/"}
              {:type "page" :targetId "yt" :url "https://www.youtube.com/watch?v=dQw4w9WgXcQ"}]]
      (is (= "yt" (:targetId (y/pick-page-target ts))))
      (is (= "other" (:targetId (y/pick-page-target (butlast ts))))))))

(deftest browser
  (with-redefs [y/home "/home/me"
                y/runtime-dir (constantly "/run/user/7")]
    (let [e (y/browser-env)
          args (str/split (get e "CHROME_UNIFIED_ARGS") #" ")]
      (is (some #{"--user-data-dir=/home/me/.var/app/com.google.Chrome/data/youtube-app"} args)
          "a profile of its own: chrome-unified then gives it the pipe, never your default profile (T494)")
      (is (some #{"--app=https://www.youtube.com"} args) "no tabs, no toolbar")
      (is (not-any? #{"--mute-audio"} args) "the window plays the video itself, with sound")
      (is (some #{"--test-type"} args) "no bar about the pipe's flag")
      (is (= "/run/user/7/yt-chrome-devtools" (get e "CHROME_DEVTOOLS_DIR")))
      (is (= "youtube" (get e "EXT_RELOAD_PROFILE")) "autoload: your extensions, no helper"))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
