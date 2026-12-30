#!/usr/bin/env snabb
;; Thin real-boundary CLI integration test exercising the compiled yt-glas binary
;; against offline Innertube JSON fixtures (zero network access).
(require '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(def yt-glas (first *command-line-args*))
(def fixtures-dir "projects/yt-glas/fixtures")

(defn run-cli [& args]
  (apply p/sh {:continue true} yt-glas args))

(def failures (atom 0))

(defn check! [label ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") label (when detail (str " -- " detail)))))

;; 1. Resolve prefers AVD VP9 1080p60 + Opus over AV1 in offline fixture.
(let [r (run-cli "resolve" "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
                 "--fixture" (str fixtures-dir "/player_vp9_h264_av1.json")
                 "--json")
      d (when (zero? (:exit r)) (json/parse-string (:out r) true))]
  (check! "resolve JSON selects AVD VP9 1080p60 + Opus and rejects AV1"
          (and (zero? (:exit r))
               (= "ok" (:playability d))
               (= "vp9" (get-in d [:video :codec]))
               (= 303 (get-in d [:video :itag]))
               (true? (get-in d [:video :hw_eligible]))
               (= 1 (:av1_candidates_rejected d))
               (= "opus" (get-in d [:audio :codec])))
          (str "exit=" (:exit r) " out=" (str/trim (:out r)) " err=" (str/trim (:err r)))))

;; 2. Resolve EDN parses cleanly with clojure.edn/read-string.
(let [r (run-cli "resolve" "dQw4w9WgXcQ"
                 "--fixture" (str fixtures-dir "/player_vp9_h264_av1.json")
                 "--prefer-codec" "h264"
                 "--edn")
      d (when (zero? (:exit r)) (edn/read-string (:out r)))]
  (check! "resolve EDN respects --prefer-codec h264"
          (and (zero? (:exit r))
               (= :ok (:playability d))
               (= :h264 (get-in d [:video :codec]))
               (= 299 (get-in d [:video :itag])))
          (str "out=" (str/trim (:out r)))))

;; 3. Play refuses silent software fallback on AV1-only stream (exit code 3).
(let [r (run-cli "play" "AV1only1234"
                 "--fixture" (str fixtures-dir "/player_av1_only.json")
                 "--dry-run")]
  (check! "play refuses AV1 software-only stream without --allow-sw (exit 3)"
          (= 3 (:exit r))
          (str "exit=" (:exit r) " err=" (str/trim (:err r)))))

;; 4. Play succeeds in --dry-run when --allow-sw is explicitly set.
(let [r (run-cli "play" "AV1only1234"
                 "--fixture" (str fixtures-dir "/player_av1_only.json")
                 "--allow-sw"
                 "--dry-run")]
  (check! "play --allow-sw --dry-run accepts AV1-only fixture"
          (zero? (:exit r))
          (str "exit=" (:exit r))))

;; 5. Login-required fixture surfaces structured error and non-zero exit.
(let [r (run-cli "resolve" "BotGate1234"
                 "--fixture" (str fixtures-dir "/player_login_required.json")
                 "--json")
      d (try (json/parse-string (:out r) true) (catch Exception _ nil))]
  (check! "login-required fixture reports playability=login-required and exit 1"
          (and (= 1 (:exit r))
               (= "login-required" (:playability d)))
          (str "exit=" (:exit r) " out=" (str/trim (:out r)))))

;; 6. Search parses offline Innertube search fixture and respects --limit.
(let [r (run-cli "search" "apple m1 avd"
                 "--fixture" (str fixtures-dir "/search_results.json")
                 "--limit" "2"
                 "--json")
      items (when (zero? (:exit r)) (json/parse-string (:out r) true))]
  (check! "search JSON returns bounded results from offline fixture"
          (and (zero? (:exit r))
               (= 2 (count items))
               (= "dQw4w9WgXcQ" (:video_id (first items))))
          (str "exit=" (:exit r) " out=" (str/trim (:out r)))))

(System/exit (if (zero? @failures) 0 1))
