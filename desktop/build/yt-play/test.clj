(ns yt-play-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing run-tests]]))

(load-file "desktop/bin/yt-play")
(alias 'y 'yt-play)
(alias 'screen 'chrome-screen)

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
  (testing "unified default mode shares the single Default Chrome browser/GPU process"
    (with-redefs [y/browser-profile (constantly nil) ; test-hygiene: ok, check unified vs isolated chrome-env shape
                  y/browser-pipe (constantly nil)]
      (let [e (screen/chrome-env (y/browser))
            args (str/split (get e "CHROME_UNIFIED_ARGS") #" ")]
        (is (some #{"--profile-directory=Default"} args))
        (is (not-any? #(str/starts-with? % "--user-data-dir=") args))
        (is (some #{"--app=https://www.youtube.com"} args) "no tabs, no toolbar")
        (is (not-any? #{"--mute-audio"} args) "the window plays the video itself, with sound")
        (is (nil? (get e "CHROME_DEVTOOLS_DIR")))
        (is (nil? (get e "EXT_RELOAD_PROFILE"))))))
  (testing "isolated profile + pipe override mode (used by e2e tests)"
    (with-redefs [y/browser-profile (constantly "/tmp/yt-iso") ; test-hygiene: ok, check isolated override shape
                  y/browser-pipe (constantly "/run/user/7/yt-chrome-devtools")]
      (let [e (screen/chrome-env (y/browser))
            args (str/split (get e "CHROME_UNIFIED_ARGS") #" ")]
        (is (some #{"--user-data-dir=/tmp/yt-iso"} args))
        (is (some #{"--app=https://www.youtube.com"} args))
        (is (some #{"--test-type"} args))
        (is (= "/run/user/7/yt-chrome-devtools" (get e "CHROME_DEVTOOLS_DIR")))
        (is (= "youtube" (get e "EXT_RELOAD_PROFILE")))))))

(def segel-config (slurp "desktop/configs/segel/init.clj"))

(defn- youtube-rule-re []
  (some->> (re-find #"\{:name \"youtube-browser\" :class \"((?:[^\"\\\\]|\\\\.)*)\"" segel-config)
           second
           (#(str/replace % "\\\\" "\\"))
           re-pattern))

(deftest window-class
  (testing "Chrome's app window class, before and after flatpak Chrome 159 (T585)"
    (doseq [c ["chrome-www.youtube.com__-Default" "com.google.Chrome.flextop.chrome-www.youtube.com__-Default"]]
      (is (screen/class? (y/browser) c) c)
      (is (re-find (youtube-rule-re) c) (str "segel's youtube-browser rule (workspace 5, fullscreen) matches " c))
      (is (str/includes? segel-config (pr-str c)) (str "segel routes Ctrl+H/R/W/L for " c))))
  (is (not (screen/class? (y/browser) "google-chrome")))
  (is (not (screen/class? (y/browser) "org.chromium.Chromium.flextop.chrome-www.youtube.com__-Default"))
      "an unknown rename is not silently accepted: yt-play workspace warns about it")
  (is (not (re-find (youtube-rule-re) "google-chrome"))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
