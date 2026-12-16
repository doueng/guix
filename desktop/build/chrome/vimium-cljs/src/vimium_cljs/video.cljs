(ns vimium-cljs.video
  (:require [clojure.string :as str]))

(def default-port
  "ext-reload's hub (EXT_RELOAD_PORT); chrome.storage.local's hubPort, when set,
  points the extension at another one, such as a test's."
  7357)

(defn hub-url [port] (str "http://127.0.0.1:" (or port default-port) "/play"))

(defn mpv-url [port] (str "http://127.0.0.1:" (or port default-port) "/mpv"))

(def yt-mappings
  "Extra mappings applied only inside the YouTube workspace browser (where
  youtube-quiet sets documentElement.dataset.ytQuiet = \"on\"): h/l scrub mpv,
  Space pauses or resumes it. Shift+H/L still navigate history."
  [["h" "mpvSeekBack"]
   ["l" "mpvSeekForward"]
   ["<space>" "mpvTogglePause"]])

(defn video-href?
  "Whether HREF looks like a video link: a YouTube watch page, a short, a live
  page or a youtu.be link. gm hints these when the page has any, else every link."
  [href]
  (boolean (and (string? href)
                (re-find #"^https?://(?:[\w-]+\.)*(?:youtube\.com/(?:watch\?(?:[^#]*&)?v=|shorts/|live/)|youtu\.be/)[\w-]{11}" href))))

(defn video-id
  "The 11-character YouTube video id in HREF (watch, shorts, live, youtu.be), or nil.
  Also matches 127.0.0.1/watch?v=... for local yt-quiet e2e fixtures."
  [href]
  (when (string? href)
    (second (or (re-find #"^https?://(?:[\w-]+\.)*youtube\.com/(?:watch\?(?:[^#]*&)?v=|shorts/|live/)([\w-]{11})" href)
                (re-find #"^https?://youtu\.be/([\w-]{11})" href)
                (re-find #"^https?://127\.0\.0\.1(?::\d+)?/(?:watch\?(?:[^#]*&)?v=|shorts/|live/)([\w-]{11})" href)))))

(defn page-time
  "The time to start from, in whole seconds, from TIMES: the currentTime of the
  page's video elements, the main one first. nil when none has moved off 0 (a
  page whose player never played: mpv's saved place or the URL's t= then wins)."
  [times]
  (some (fn [t] (when (and (number? t) (> t 0.5)) (js/Math.floor t))) times))

(defn request
  "The /play body for the page at URL with START seconds and HOVERED, the link
  under the mouse; nil keys left out."
  [url start hovered]
  (cond-> {:url url}
    start (assoc :start start)
    (and (string? hovered) (not (str/blank? hovered))) (assoc :hovered hovered)))
