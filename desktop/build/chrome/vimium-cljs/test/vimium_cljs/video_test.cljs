(ns vimium-cljs.video-test
  (:require [cljs.test :refer [deftest is testing]]
            [vimium-cljs.config :as config]
            [vimium-cljs.dispatch :as dispatch]
            [vimium-cljs.keys :as keys]
            [vimium-cljs.video :as video]))

(deftest video-href
  (testing "YouTube's video links"
    (doseq [u ["https://www.youtube.com/watch?v=aqz-KE-bpKQ"
               "https://www.youtube.com/watch?v=aqz-KE-bpKQ&t=30s"
               "https://www.youtube.com/watch?list=PL1&v=aqz-KE-bpKQ"
               "https://m.youtube.com/watch?v=aqz-KE-bpKQ"
               "https://www.youtube.com/shorts/aqz-KE-bpKQ"
               "https://www.youtube.com/live/aqz-KE-bpKQ"
               "https://youtu.be/aqz-KE-bpKQ?t=4"]]
      (is (video/video-href? u) u)))
  (testing "other links"
    (doseq [u [nil "" "https://www.youtube.com/" "https://www.youtube.com/@Blender"
               "https://www.youtube.com/feed/subscriptions" "https://www.youtube.com/watch?v=short"
               "https://example.com/watch?v=aqz-KE-bpKQ" "https://notyoutube.com/watch?v=aqz-KE-bpKQ"
               "javascript:void(0)"]]
      (is (not (video/video-href? u)) (pr-str u))))
  (testing "video-id extracts the 11-char id for auto-play"
    (is (= "aqz-KE-bpKQ" (video/video-id "https://www.youtube.com/watch?v=aqz-KE-bpKQ&t=30s")))
    (is (= "aqz-KE-bpKQ" (video/video-id "https://www.youtube.com/shorts/aqz-KE-bpKQ")))
    (is (= "aqz-KE-bpKQ" (video/video-id "https://youtu.be/aqz-KE-bpKQ")))
    (is (= "AAAAAAAAAAA" (video/video-id "http://127.0.0.1:12345/watch?v=AAAAAAAAAAA")))
    (is (nil? (video/video-id "https://www.youtube.com/feed/history")))
    (is (nil? (video/video-id "https://example.com/watch?v=aqz-KE-bpKQ")))))

(deftest page-time
  (is (= 754 (video/page-time [754.9])) "whole seconds")
  (is (= 12 (video/page-time [0 12.2])) "the first video that moved")
  (is (nil? (video/page-time [0 0.2])) "a player that never played gives none")
  (is (nil? (video/page-time [])) "no video")
  (is (nil? (video/page-time [js/NaN nil])) "no number"))

(deftest hub
  (is (= "http://127.0.0.1:7357/play" (video/hub-url nil)) "ext-reload's hub")
  (is (= "http://127.0.0.1:18000/play" (video/hub-url 18000)) "or the one hubPort names")
  (is (= "http://127.0.0.1:7357/mpv" (video/mpv-url nil)))
  (is (= "http://127.0.0.1:18000/mpv" (video/mpv-url 18000))))

(deftest yt-workspace-keys
  (let [base-trie (keys/trie (keys/effective-mappings (keys/mappings-text config/key-mappings)))
        yt-trie (keys/trie (keys/effective-mappings (keys/mappings-text (concat config/key-mappings video/yt-mappings))))
        cmd-of (fn [trie ks] (get-in (dispatch/decide {:trie trie} dispatch/initial :page {:ks ks :esc? false :text? true})
                                     [:effect 1 :command]))]
    (testing "YouTube workspace maps h/l/Space to mpv while normal Chrome keeps goBack/goForward/pass"
      (is (= "mpvSeekBack" (cmd-of yt-trie "h")))
      (is (= "mpvSeekForward" (cmd-of yt-trie "l")))
      (is (= "mpvTogglePause" (cmd-of yt-trie "<space>")))
      (is (= "goBack" (cmd-of yt-trie "H")) "Shift+H still goes back")
      (is (= "goForward" (cmd-of yt-trie "L")) "Shift+L still goes forward")
      (is (= "goBack" (cmd-of base-trie "h")))
      (is (= "goForward" (cmd-of base-trie "l")))
      (is (nil? (cmd-of base-trie "<space>"))))
    (testing "h/l/Space still type normally in inputs and select hints in hints mode"
      (doseq [ks ["h" "l" "<space>"]]
        (is (= [:type] (:effect (dispatch/decide {:trie yt-trie} dispatch/initial :field {:ks ks :esc? false :text? true}))))
        (is (= [:handler :hints] (:effect (dispatch/decide {:trie yt-trie} (assoc dispatch/initial :mode :hints) :page {:ks ks :esc? false :text? true}))))))))

(deftest request
  (is (= {:url "u"} (video/request "u" nil nil)))
  (is (= {:url "u" :start 5 :hovered "h"} (video/request "u" 5 "h")))
  (is (= {:url "u"} (video/request "u" nil "  ")) "a blank link is none"))
