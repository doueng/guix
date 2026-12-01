(ns socratic.server-test
  "The server over HTTP, with a throwaway store and test/fake_claude.clj."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [socratic.claude :as claude]
            [socratic.db :as db]
            [socratic.optimiser :as optimiser]
            [socratic.server :as server]
            [socratic.sessions :as sessions]))

(def ^:dynamic *base* nil)
(def ^:dynamic *log* nil)

(defn- with-server [f]
  (let [data (str (fs/create-temp-dir {:prefix "socratic-test"}))
        log (str (fs/path data "fake-claude.log"))
        static (str (fs/create-temp-dir {:prefix "socratic-static"}))]
    (spit (str (fs/path static "index.html")) "<script src=\"/assets/app.js\"></script>")
    (fs/create-dirs (fs/path static "assets"))
    (spit (str (fs/path static "assets" "app.js")) "1")
    (reset! sessions/data-override data)
    (reset! claude/program ["env" (str "FAKE_CLAUDE_LOG=" log) "bb" (str (fs/absolutize "test/fake_claude.clj"))])
    (let [{:keys [port stop]} (server/start! {:port 0 :static-dir static :db-path (str (fs/path data "socratic.db"))})]
      (try (binding [*base* (str "http://127.0.0.1:" port) *log* log] (f))
           (finally (stop) (reset! claude/program nil) (reset! sessions/data-override nil))))))

(use-fixtures :once with-server)

(defn- curl [& args]
  (let [r (apply p/shell {:out :string :err :string :continue true} "curl" "-s" "--compressed" args)]
    (:out r)))

(defn- post [path body] (json/parse-string (curl "-X" "POST" "-d" (json/generate-string body) (str *base* path)) true))
(defn- get-json [path] (json/parse-string (curl (str *base* path)) true))

(deftest assets-are-hashed-and-cached
  (let [html (curl (str *base* "/"))
        asset (second (re-find #"(/assets/app\.[0-9a-f]{12}\.js)" html))
        headers (curl "-D" "-" "-o" "/dev/null" "-H" "Accept-Encoding: gzip" (str *base* asset))]
    (is asset)
    (is (str/includes? headers "immutable"))
    (is (str/includes? (str/lower-case headers) "content-encoding: gzip"))
    (let [etag (second (re-find #"(?i)etag: (\S+)" headers))]
      (is (str/includes? (curl "-D" "-" "-o" "/dev/null" "-H" (str "If-None-Match: " etag) (str *base* asset)) " 304")))))

(deftest sync-is-idempotent
  (let [card {:id "k1" :subject "julius-caesar" :kind "manual" :front "Q" :back "A" :refs [] :created-at 5 :updated-at 5}
        log {:id "r1" :card "k1" :rating 3 :at 1000}
        a (post "/api/sync" {:cursor 0 :cards [card] :logs [log]})
        b (post "/api/sync" {:cursor (:cursor a) :cards [card] :logs [log]})]
    (is (= {:cards 1 :logs 1} (:accepted a)))
    (is (= {:cards 0 :logs 0} (:accepted b)) "a retry changes nothing")
    (is (empty? (:logs b)))
    (is (= "FSRS-7" (get-in a [:settings :model])))
    (testing "an older edit does not replace a newer one"
      (post "/api/sync" {:cursor 0 :cards [(assoc card :front "new" :updated-at 9)]})
      (post "/api/sync" {:cursor 0 :cards [(assoc card :front "old" :updated-at 7)]})
      (is (= "new" (:front (db/card "k1")))))))

(defn- turn [id text]
  (let [out (curl "-N" "-X" "POST" "-d" (json/generate-string {:text text}) (str *base* "/api/sessions/" id "/turn"))
        events (for [[_ ev data] (re-seq #"event: (\w+)\ndata: (.*)" out)] [ev (json/parse-string data true)])]
    {:events events :done (some (fn [[ev d]] (when (= "done" ev) d)) events)}))

(deftest a-tutor-session
  (let [s (post "/api/sessions" {:subject "julius-caesar" :focus {:kind "scene" :value "3.2"}})
        first-turn (turn (:id s) nil)
        streamed (apply str (keep (fn [[ev d]] (when (= "delta" ev) (:append d))) (:events first-turn)))
        second-turn (turn (:id s) "He wants to seem harmless.")
        starts (keep :start (map edn/read-string (str/split-lines (slurp *log*))))]
    (is (= "Act 3, Scene 2: The Forum: Brutus's speech, then Antony's funeral oration" (:title s)))
    (testing "the reply streams without its hidden block"
      (is (str/includes? streamed "Question 1"))
      (is (not (str/includes? streamed "<app")))
      (is (= (get-in first-turn [:done :message :text]) (str/trim streamed))))
    (is (= ["3.2.82-83"] (get-in first-turn [:done :message :refs])))
    (is (= ["antony-irony" "crowd"] (map :id (get-in first-turn [:done :skills]))))
    (testing "the tutor's cards are stored, minus the one whose ref is not in the text"
      (is (= 1 (count (get-in second-turn [:done :cards]))))
      (is (= 1 (get-in second-turn [:done :dropped])))
      (is (= "rhetoric" (:kind (db/card (:id (first (get-in second-turn [:done :cards]))))))))
    (testing "Claude Code runs without tools or settings, on a session id, then resumes it"
      (let [a (first starts)]
        (is (some #{"--tools"} a))
        (is (= "" (second (drop-while #(not= "--tools" %) a))))
        (is (some #{"--session-id"} a))
        (is (not (some #(str/includes? % "api-key") a))))
      (is (= 1 (count starts)) "one process for the whole session"))
    (testing "the session keeps its map and messages"
      (let [v (get-json (str "/api/sessions/" (:id s)))]
        (is (= "teaching" (:phase v)))
        (is (= 4 (count (:messages v))))))
    (testing "after the process ends, the next turn resumes the session"
      (claude/stop! (:id s))
      (turn (:id s) "show progress")
      (let [starts (keep :start (map edn/read-string (str/split-lines (slurp *log*))))]
        (is (some #{"--resume"} (last starts)))))))

(deftest optimising-waits-for-enough-history
  (is (not (optimiser/due? {:reviews 399 :last-fit-reviews nil})))
  (is (optimiser/due? {:reviews 400 :last-fit-reviews nil}))
  (is (not (optimiser/due? {:reviews 500 :last-fit-reviews 400})))
  (is (optimiser/due? {:reviews 600 :last-fit-reviews 400})))
