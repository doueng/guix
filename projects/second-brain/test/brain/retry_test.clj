(ns brain.retry-test
  "The fetcher against a scripted site on loopback and a clock the test moves."
  (:require [brain.db :as db]
            [brain.db-test :refer [with-db]]
            [brain.enrich :as enrich]
            [brain.props :as props]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [org.httpkit.server :as server]))

(def hour 3600)

(def gen-answer
  (gen/frequency [[8 (gen/elements [429 503 522])] [2 (gen/elements [200 404 500 403])]]))

(def gen-case
  (gen/let [;; One answer for good lets a case reach the last try; mixed scripts end sooner.
            scripts (gen/vector (gen/frequency [[1 (gen/vector gen-answer 8)]
                                                [2 (gen/fmap #(vec (repeat 8 %)) (gen/elements [429 503 522]))]
                                                [2 (gen/fmap #(into (vec (repeat % 503)) (repeat 8 200)) (gen/choose 1 5))]])
                                2 4)
            legacy (gen/vector (gen/elements [nil nil "error 429" "error HttpTimeoutException" "error 500" "dead" "ok" "skipped"])
                               (count scripts))
            waits (gen/one-of [(gen/vector (gen/elements [0 1 (dec (* 6 hour)) (* 6 hour) (* 12 hour) (* 100 hour)]) 1 9)
                               (gen/return (vec (repeat 7 (* 100 hour))))])]
    {:scripts scripts :legacy legacy :waits waits}))

(defn- due? [{:keys [state tries due]} now]
  (case state :new true :waiting (and (< tries 5) (<= due now)) :done false))

(defn- fetched
  "The model of one item after a fetch at NOW: the wait doubles from six hours."
  [{:keys [script tries] :as item} now]
  (let [answer (first script)
        tries (if (#{429 503 522} answer) (inc tries) tries)]
    (props/reached! answer)
    (when (= 5 tries) (props/reached! :gave-up))
    (when (and (= 200 answer) (pos? tries)) (props/reached! :recovered))
    (merge item {:script (rest script) :hits (inc (:hits item)) :tries tries}
           (if (#{429 503 522} answer)
             {:state :waiting :due (+ now (* hour (nth [6 12 24 48 96] (dec tries))))}
             {:state :done}))))

(defn- site
  "Answers /N with the next entry of script N, counting each request in HITS."
  [scripts hits]
  (fn [{:keys [uri]}]
    (let [n (parse-long (subs uri 1))
          answer (get-in scripts [n (dec (get (swap! hits update n (fnil inc 0)) n))])]
      {:status answer :headers {"Content-Type" "text/html"} :body "<body>words</body>"})))

(defn- holds? [{:keys [scripts legacy waits]}]
  (let [hits (atom {})
        stop (server/run-server (site scripts hits) {:ip "127.0.0.1" :port 0})
        base (str "http://127.0.0.1:" (:local-port (meta stop)) "/")
        now (atom 1000000)]
    (try
      (with-db
        (db/record-saves! (for [n (range (count scripts))]
                            {:norm-url (str base n) :url (str base n) :title (str n) :site (str "site" n)
                             :kind "page" :source "chrome" :saved-at 1 :tags []}))
        (doseq [[n status] (map-indexed vector legacy) :when status]
          (db/exec! (str "UPDATE items SET fetched_at = 1, fetch_status = " (db/lit status) " WHERE title = '" n "'")))
        (binding [enrich/*allow-private* true]
          (loop [model (mapv (fn [script status]
                               {:script script :hits 0 :tries 0 :due 0
                                :state (cond (nil? status) :new
                                             (#{"error 429" "error HttpTimeoutException"} status) :waiting
                                             :else :done)})
                             scripts legacy)
                 [wait & more :as waits] waits]
            (if (empty? waits)
              true
              (do
                (swap! now + wait)
                (let [model (mapv #(if (due? % @now) (fetched % @now) %) model)]
                  (enrich/enrich! {:delay-ms 0 :clock #(deref now)})
                  (if (= (mapv :hits model) (mapv #(get @hits % 0) (range (count scripts))))
                    (recur model more)
                    false)))))))
      (finally (stop)))))

(deftest transient-failures-are-retried
  (is (props/check
       "a busy site is asked again after 6, 12, 24 and 48 hours, others never" 25
       [429 503 522 :gave-up :recovered]
       (prop/for-all [c gen-case] (holds? c)))))

(deftest a-site-that-never-answers-is-retried
  (let [stop (server/run-server #(server/as-channel % {}) {:ip "127.0.0.1" :port 0})
        link (str "http://127.0.0.1:" (:local-port (meta stop)) "/")]
    (try
      (with-db
        (db/record-saves! [{:norm-url link :url link :title "Slow" :site "slow" :kind "page" :source "chrome" :saved-at 1}])
        (binding [enrich/*allow-private* true enrich/*timeout-ms* 100]
          (is (= {"error" 1} (enrich/enrich! {:delay-ms 0 :clock (constantly 1000)}))))
        (is (= [0 1] (mapv #(count (enrich/pending 9 (+ 1000 %))) [(dec (* 6 hour)) (* 6 hour)]))))
      (finally (stop)))))
