(ns yt-play-test
  "desktop/bin/yt-play's pure parts (T489): YouTube URLs and times, the ytdl
  format, mpv's argv and IPC lines, which Chrome tab and video from-chrome
  takes, and the split layout."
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
    (is (= "dQw4w9WgXcQ" (y/video-id (y/watch-url "dQw4w9WgXcQ"))))
    (is (nil? (y/video-id "/home/me/clip.webm")))))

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
  (let [a (y/mpv-argv {:mpv "mpv" :socket "/run/s.sock" :hook "/run/h.lua" :ytdlp "/d/yt-dlp"
                       :max-height 1440 :url "https://www.youtube.com/watch?v=dQw4w9WgXcQ" :start 12.5 :fullscreen true})]
    (doseq [flag ["--wayland-app-id=dev.engstrand.YtPlayer" "--vo=dmabuf-wayland" "--hwdec=vaapi"
                  "--vaapi-device=/dev/dri/renderD128" "--input-ipc-server=/run/s.sock" "--keep-open=yes"
                  "--osd-duration=1000" "--save-position-on-quit" "--ytdl-raw-options=js-runtimes=node"
                  "--script-opts=osc-hidetimeout=1000,ytdl_hook-ytdl_path=/d/yt-dlp"
                  (str "--ytdl-format=" (y/format-string 1440))
                  "--script=/run/h.lua" "--start=12.5" "--fullscreen"]]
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

(deftest hook
  (let [lua (y/hook-lua)]
    (is (str/includes? lua "'on_unload'"))
    (is (str/includes? lua "'_unloaded'"))
    (is (str/includes? lua "'_closed'"))
    (is (str/includes? lua "detach = true") "mpv does not wait for the sync")
    (is (not (str/includes? lua "YT_PLAY")) "the placeholder is filled")))

(def watch-tab {:targetId "T1" :url "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=30s"
                :title "A video - YouTube" :focus false :visible true :hovered nil})
(def feed-tab {:targetId "T2" :url "https://www.youtube.com/feed/subscriptions" :title "Subscriptions - YouTube"
               :focus false :visible true :hovered "https://www.youtube.com/watch?v=abcdefghijk&pp=x"})

(deftest which-tab
  (is (= "T2" (:targetId (y/pick-tab [watch-tab (assoc feed-tab :focus true)] nil))) "focus wins")
  (is (= "T1" (:targetId (y/pick-tab [watch-tab feed-tab] "A video - YouTube - Google Chrome")))
      "else the visible tab Chrome's focused window is titled after")
  (is (= "T1" (:targetId (y/pick-tab [watch-tab (assoc feed-tab :visible false)] nil))) "else the only visible one")
  (is (nil? (y/pick-tab [watch-tab feed-tab] nil)) "two visible, no focus, no title: none")
  (is (nil? (y/pick-tab [] "x"))))

(deftest what-to-play
  (testing "a watch tab: its video from where the page was, synced back"
    (is (= {:url "https://www.youtube.com/watch?v=dQw4w9WgXcQ" :start 75.25 :target "T1" :id "dQw4w9WgXcQ"}
           (y/plan watch-tab {:t 75.25}))))
  (testing "during an ad the page's time is the ad's: the URL's t= instead"
    (is (= 30.0 (:start (y/plan watch-tab {:t nil})))))
  (testing "a feed: the hovered video from its start, nothing to sync back to"
    (is (= {:url "https://www.youtube.com/watch?v=abcdefghijk" :start nil :id "abcdefghijk"}
           (y/plan feed-tab nil))))
  (testing "a feed with nothing hovered: nothing"
    (is (nil? (y/plan (assoc feed-tab :hovered nil) nil)))))

(deftest take
  (is (str/ends-with? (y/take-js true) "})(true)"))
  (is (str/ends-with? (y/take-js false) "})(false)") "a dry run leaves the video playing"))

(deftest history-sync-js
  (let [js (y/sync-js 61.5 600.0)]
    (is (str/ends-with? js "(61.5, 600.0)"))
    (is (str/includes? js "seekTo"))
    (is (str/includes? js "pauseVideo"))
    (is (str/includes? js "dur * 0.95"))))

(deftest layout
  (is (= [:hsplit {:ratio 0.35} [:win 3] [:win 9]] (y/split-tree 3 9 0.65))
      "Chrome left with 35 %, the player right with 65 %"))

(deftest closing
  (let [t (y/split-tree 3 9 0.65)]
    (is (y/ours-after-close? t t) "segel has not pruned it yet")
    (is (y/ours-after-close? t [:win 3]) "segel pruned the player: Chrome alone")
    (is (not (y/ours-after-close? t [:win 9])))
    (is (not (y/ours-after-close? t [:hsplit {:ratio 0.5} [:win 3] [:win 4]])) "someone else's layout")
    (is (not (y/ours-after-close? t nil)))))

(deftest options
  (is (= [["open" "u"] {:start 90.0 :fullscreen true :queue true}]
         (y/parse-opts ["open" "u" "--start" "1m30s" "--fullscreen" "--queue"])))
  (is (= [["seek" "-10"] {}] (y/parse-opts ["seek" "-10"])) "a negative number is no flag")
  (is (thrown? Exception (y/parse-opts ["open" "u" "--start" "soon"]))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
