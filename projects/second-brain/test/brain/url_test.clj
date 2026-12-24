(ns brain.url-test
  (:require [brain.url :as url]
            [clojure.test :refer [deftest is are]]))

(deftest normalize-table
  (are [in out] (= out (url/normalize in))
    "http://www.Example.com/"                          "https://example.com"
    "https://example.com/a/b/"                         "https://example.com/a/b"
    "https://example.com:443/a#section"                "https://example.com/a"
    "https://example.com/a?utm_source=x&b=2&a=1"       "https://example.com/a?a=1&b=2"
    "https://example.com/a?fbclid=abc"                 "https://example.com/a"
    "https://example.com/app#/inbox"                   "https://example.com/app#/inbox"
    "https://twitter.com/jack/status/20?s=20&t=abc"    "https://x.com/i/status/20"
    "https://mobile.twitter.com/jack/status/20"        "https://x.com/i/status/20"
    "https://x.com/i/web/status/20"                    "https://x.com/i/status/20"
    "https://x.com/jack/status/20/photo/1"             "https://x.com/i/status/20"
    "https://x.com/jack"                               "https://x.com/jack"
    "https://old.reddit.com/r/emacs/comments/1/x/"     "https://reddit.com/r/emacs/comments/1/x"
    "https://youtu.be/dQw4w9WgXcQ?t=42"                "https://youtube.com/watch?v=dQw4w9WgXcQ"
    "https://m.youtube.com/watch?v=dQw4w9WgXcQ&feature=share" "https://youtube.com/watch?v=dQw4w9WgXcQ"
    "https://news.ycombinator.com/item?id=1"           "https://news.ycombinator.com/item?id=1"
    "https://www.co.uk/x"                              "https://co.uk/x"
    "https://youtu.be/dQw4w9WgXcQ/"                    "https://youtube.com/watch?v=dQw4w9WgXcQ"
    "https://youtu.be"                                 "https://youtu.be"
    "https://github.com/o/r/blob/x?ref=main"           "https://github.com/o/r/blob/x?ref=main"
    "javascript:alert(1)"                              nil
    "chrome://settings"                                nil
    ""                                                 nil
    nil                                                nil))

(deftest same-page-same-key
  (is (= (url/normalize "http://www.example.com/post/?utm_campaign=a#top")
         (url/normalize "https://example.com/post")))
  (is (not= (url/normalize "https://example.com/?p=1")
            (url/normalize "https://example.com/?p=2"))))

(deftest kinds
  (are [in k] (= k (url/kind in))
    "https://x.com/jack/status/20"             "post"
    "https://www.youtube.com/watch?v=abc"      "video"
    "https://github.com/babashka/babashka"     "repo"
    "https://github.com/babashka/babashka/issues/1" "page"
    "https://news.ycombinator.com/item?id=1"   "thread"
    "https://example.com/paper.PDF"            "pdf"
    "https://example.com/"                     "page"))

(deftest raw-host
  (is (= "www.example.com" (url/raw-host "http://user:pw@WWW.Example.com:8080/a")))
  (is (nil? (url/raw-host "file:///x"))))

(deftest site
  (is (= "x.com" (url/site "https://twitter.com/jack")))
  (is (nil? (url/site "file:///tmp/a"))))
