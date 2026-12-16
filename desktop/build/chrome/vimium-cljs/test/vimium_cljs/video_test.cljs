(ns vimium-cljs.video-test
  (:require [cljs.test :refer [deftest is testing]]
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
      (is (not (video/video-href? u)) (pr-str u)))))

(deftest page-time
  (is (= 754 (video/page-time [754.9])) "whole seconds")
  (is (= 12 (video/page-time [0 12.2])) "the first video that moved")
  (is (nil? (video/page-time [0 0.2])) "a player that never played gives none")
  (is (nil? (video/page-time [])) "no video")
  (is (nil? (video/page-time [js/NaN nil])) "no number"))

(deftest hub
  (is (= "http://127.0.0.1:7357/play" (video/hub-url nil)) "ext-reload's hub")
  (is (= "http://127.0.0.1:18000/play" (video/hub-url 18000)) "or the one hubPort names"))

(deftest request
  (is (= {:url "u"} (video/request "u" nil nil)))
  (is (= {:url "u" :start 5 :hovered "h"} (video/request "u" 5 "h")))
  (is (= {:url "u"} (video/request "u" nil "  ")) "a blank link is none"))
