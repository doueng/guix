(ns yt-play-test
  "desktop/bin/yt-play's pure parts (T489): YouTube URLs and times, the ytdl
  format, mpv's argv and IPC lines, what M's page sends plays, the workspace's
  layout and how the YouTube browser starts."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing run-tests]]))

(load-file "desktop/bin/yt-play")
(alias 'y 'yt-play)

(deftest urls
  (testing "each way YouTube spells a video"
    (doseq [[u id kind start]
            [["https://www.youtube.com/watch?v=dQw4w9WgXcQ" "dQw4w9WgXcQ" :watch nil]
             ["https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PL123&index=2&t=1m30s" "dQw4w9WgXcQ" :watch 90.0]
             ["https://m.youtube.com/watch?t=42&v=dQw4w9WgXcQ" "dQw4w9WgXcQ" :watch 42.0]
             ["https://music.youtube.com/watch?v=dQw4w9WgXcQ" "dQw4w9WgXcQ" :watch nil]
             ["https://youtu.be/dQw4w9WgXcQ?t=1h2m3s" "dQw4w9WgXcQ" :watch 3723.0]
             ["https://www.youtube.com/shorts/abc_DEF-123" "abc_DEF-123" :short nil]
             ["https://www.youtube.com/live/dQw4w9WgXcQ?si=x" "dQw4w9WgXcQ" :watch nil]
             ["https://www.youtube.com/embed/dQw4w9WgXcQ?start=17" "dQw4w9WgXcQ" :watch 17.0]
             ["  https://WWW.YouTube.com/watch?v=dQw4w9WgXcQ  " "dQw4w9WgXcQ" :watch nil]]]
      (is (= {:id id :kind kind :start start} (y/parse-url u)) u)))
  (testing "anything else is no video"
    (doseq [u ["https://www.youtube.com/" "https://www.youtube.com/feed/subscriptions"
               "https://www.youtube.com/@channel/videos" "https://www.youtube.com/watch?v=short"
               "https://www.youtube.com/watch?v=dQw4w9WgXcQ%22" "https://vimeo.com/watch?v=dQw4w9WgXcQ"
               "https://evil.example/youtube.com/watch?v=dQw4w9WgXcQ" "not a url" nil ""]]
      (is (nil? (y/parse-url u)) (pr-str u))))
  (testing "the canonical URL names the video alone and parses back"
    (is (= "https://www.youtube.com/watch?v=dQw4w9WgXcQ" (y/watch-url "dQw4w9WgXcQ")))
    (is (= "dQw4w9WgXcQ" (:id (y/parse-url (y/watch-url "dQw4w9WgXcQ")))))))

(deftest times
  (is (= 90.0 (y/parse-time "90")))
  (is (= 12.5 (y/parse-time "12.5")))
  (is (= 90.0 (y/parse-time "90s")))
  (is (= 120.0 (y/parse-time "2m")))
  (is (= 3723.0 (y/parse-time "1h2m3s")))
  (is (nil? (y/parse-time "")))
  (is (nil? (y/parse-time "soon")))
  (is (nil? (y/parse-time nil))))

(deftest ytdl-format
  (testing "the person's choice: VP9 SDR to 1440p with Opus, then H.264 to 1080p, never AV1"
    (is (= (str "bestvideo[vcodec^=vp9][height<=1440][dynamic_range!=HDR]+bestaudio[acodec^=opus]"
                "/bestvideo[vcodec^=avc1][height<=1080]+bestaudio/best[vcodec!^=av01]")
           (y/format-string 1440))))
  (testing "a lower cap lowers H.264's too"
    (is (str/includes? (y/format-string 720) "[vcodec^=vp9][height<=720]"))
    (is (str/includes? (y/format-string 720) "[vcodec^=avc1][height<=720]")))
  (testing "the cap comes from config.edn, 1440 without one"
    (with-redefs [y/config-file (constantly "/nonexistent/config.edn")]
      (is (= 1440 (:max-height (y/config)))))))

(deftest argv
  (let [a (y/mpv-argv {:mpv "mpv" :socket "/run/s.sock" :hook "/run/h.lua" :input-conf "/run/input.conf" :ytdlp "/d/yt-dlp"
                       :max-height 1440 :url "https://www.youtube.com/watch?v=dQw4w9WgXcQ" :start 12.5 :fullscreen true})]
    (doseq [flag ["--wayland-app-id=dev.engstrand.YtPlayer" "--vo=dmabuf-wayland" "--hwdec=vaapi"
                  "--vaapi-device=/dev/dri/renderD128" "--input-ipc-server=/run/s.sock" "--keep-open=yes"
                  "--osd-duration=1000" "--save-position-on-quit" "--ytdl-raw-options=js-runtimes=node"
                  "--script-opts=osc-hidetimeout=1000,ytdl_hook-ytdl_path=/d/yt-dlp"
                  (str "--ytdl-format=" (y/format-string 1440))
                  "--script=/run/h.lua" "--input-conf=/run/input.conf" "--start=12.5" "--fullscreen"]]
      (is (some #{flag} a) flag))
    (is (= ["--" "https://www.youtube.com/watch?v=dQw4w9WgXcQ"] (take-last 2 a)) "the URL comes last, after --"))
  (let [a (y/mpv-argv {:mpv "mpv" :socket "s" :max-height 1080 :url "u"})]
    (is (some #{"--script-opts=osc-hidetimeout=1000"} a) "no user yt-dlp: mpv's own (Guix's)")
    (is (some #{"--ytdl-raw-options=js-runtimes=node,remote-components=ejs:github"} a)
        "which fetches the challenge solver it lacks")
    (is (not-any? #(str/starts-with? % "--start") a))
    (is (not-any? #{"--fullscreen"} a))))

(deftest ipc
  (is (= {:command ["seek" -10.0 "relative"] :request_id 7}
         (json/parse-string (y/ipc-line ["seek" -10.0 "relative"] 7) true)))
  (is (str/ends-with? (y/ipc-line ["quit"] 1) "\n") "one command per line")
  (is (= ["loadfile" "u" "replace"] (y/loadfile-command "u" {})))
  (is (= ["loadfile" "u" "append-play"] (y/loadfile-command "u" {:queue true})))
  (is (= ["loadfile" "u" "replace" -1 "start=61.5"] (y/loadfile-command "u" {:start 61.5}))
      "mpv 0.38+: the index comes before the options"))

(deftest idle
  (let [a (y/mpv-argv {:mpv "mpv" :socket "s" :max-height 1440 :start 5})]
    (is (some #{"--idle=yes"} a) "the workspace's player waits for a video")
    (is (not-any? #{"--"} a) "no URL")
    (is (not-any? #(str/starts-with? % "--start") a) "and no time without one")))

(deftest hook
  (let [lua (y/hook-lua)]
    (is (str/includes? lua "'on_unload'"))
    (is (str/includes? lua "write-watch-later-config") "each video keeps its place when another replaces it")))

(deftest mpv-input-conf
  (let [conf (y/input-conf)]
    (is (str/includes? conf "h seek -10\n"))
    (is (str/includes? conf "l seek 10\n"))
    (is (str/includes? conf "SPACE cycle pause\n"))))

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

(def watch "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=30s")
(def feed "https://www.youtube.com/feed/subscriptions")
(def hovered "https://www.youtube.com/watch?v=abcdefghijk&pp=x")

(deftest what-to-play
  (testing "a watch page: its video from where the page's player stands"
    (is (= {:url "https://www.youtube.com/watch?v=dQw4w9WgXcQ" :start 75.0}
           (y/plan {:url watch :start 75.0 :hovered hovered}))
        "the page's own video wins over a hovered link"))
  (testing "a player that never moved (youtube-quiet keeps it at 0): the URL's t="
    (is (= 30.0 (:start (y/plan {:url watch :start 0.0}))))
    (is (nil? (:start (y/plan {:url "https://www.youtube.com/watch?v=dQw4w9WgXcQ"})))
        "nor that: mpv's saved place"))
  (testing "a feed: the hovered video, from its own t= if any"
    (is (= {:url "https://www.youtube.com/watch?v=abcdefghijk" :start nil}
           (y/plan {:url feed :start 12.0 :hovered hovered}))))
  (testing "a hinted link comes as the URL"
    (is (= "https://www.youtube.com/watch?v=abcdefghijk" (:url (y/plan {:url hovered})))))
  (testing "neither a video nor pointing at one: nothing"
    (is (nil? (y/plan {:url feed})))
    (is (nil? (y/plan {:url feed :hovered "https://www.youtube.com/@channel"})))
    (is (nil? (y/plan {:url nil}))))
  (testing "send! says so, and plays nothing"
    (let [opened (atom nil)]
      (with-redefs [y/open! (fn [u o] (reset! opened [u o]))]
        (is (= {:ok false :message "Not a video: open one, point at one, or hint one with gm"} (y/send! {:url feed})))
        (is (nil? @opened))
        (is (= {:ok true :message "Playing in mpv from 1:15"} (y/send! {:url watch :start 75.0})))
        (is (= ["https://www.youtube.com/watch?v=dQw4w9WgXcQ" {:start 75.0}] @opened))))))

(deftest layout
  (is (= [:hsplit {:ratio (/ 1.0 3)} [:win 3] [:win 9]] (y/layout-tree 3 9))
      "the browser a third on the left, the player two thirds on the right"))

(deftest browser
  (with-redefs [y/home "/home/me"
                y/runtime-dir (constantly "/run/user/7")]
    (let [e (y/browser-env)
          args (str/split (get e "CHROME_UNIFIED_ARGS") #" ")]
      (is (some #{"--user-data-dir=/home/me/.var/app/com.google.Chrome/data/youtube-app"} args)
          "a profile of its own: chrome-unified then gives it the pipe, never your default profile (T494)")
      (is (some #{"--app=https://www.youtube.com"} args) "no tabs, no toolbar")
      (is (some #{"--mute-audio"} args) "never a sound from the page")
      (is (some #{"--test-type"} args) "no bar about the pipe's flag")
      (is (= "/run/user/7/yt-chrome-devtools" (get e "CHROME_DEVTOOLS_DIR")))
      (is (= "youtube" (get e "EXT_RELOAD_PROFILE")) "autoload: youtube-quiet, no helper"))))

(deftest options
  (is (= [["open" "u"] {:start 90.0 :fullscreen true :queue true}]
         (y/parse-opts ["open" "u" "--start" "1m30s" "--fullscreen" "--queue"])))
  (is (= [["send" "u"] {:start 12.5 :hovered "h"}]
         (y/parse-opts ["send" "u" "--start" "12.5" "--hovered" "h"])))
  (is (= [["seek" "-10"] {}] (y/parse-opts ["seek" "-10"])) "a negative number is no flag")
  (is (thrown? Exception (y/parse-opts ["open" "u" "--start" "soon"]))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
