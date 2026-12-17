(ns varv.super-cli-test
  "What an agent sees from `varv super` on the command line: a bounded list,
  help that names each command's result, and a wait that survives restarts."
  (:require [varv.hermetic :as hermetic :refer [wait-for]]
            [babashka.fs :as fs]
            [varv.super :as super]
            [varv.super.client :as client]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :once hermetic/fixture)

(defn- rows [section status n]
  (vec (for [i (range n)] {:id (str "T" i) :title (str "thread " i " " (apply str (repeat 60 "x")))
                           :status status :line (apply str (repeat 300 "l")) :section section})))

(def ^:private big
  {:badge 1
   :sections [{:section :stopped-on-you :title "Stopped on you" :threads (rows :stopped-on-you :on-you 2)}
              {:section :quiet :title "Quiet" :threads (rows :quiet :done 400)}
              {:section :archived :title "Archived" :threads (rows :archived :archived 600)}]})

(deftest list-is-bounded-whatever-the-history
  (let [text (client/list-text big {:all false :limit 10} "status")
        lines (str/split-lines text)]
    (is (< (count text) 4000) "1000 threads print in a few KB")
    (is (= 12 (count (filter #(re-find #"^  T\d+ " %) lines))) "2 + at most 10 per section, archived none")
    (is (some #{"ARCHIVED (600)"} lines) "archived threads are only counted")
    (is (some #{"  ... 390 more (--all or --limit N)"} lines))
    (is (not (str/includes? text "lll")) "no summary lines by default")
    (is (str/includes? text "varv super thread '{:id") "it points to the one-thread read")
    (is (some #(re-find #"^  T0    on-you   thread 0" %) lines) "id, status, title"))
  (testing "--limit and --all show more"
    (is (= 22 (count (re-seq #"(?m)^  T\d+ " (client/list-text big {:limit 20} "s")))))
    (let [all (client/list-text big {:all true} "s")]
      (is (= 1002 (count (re-seq #"(?m)^  T\d+ " all))))
      (is (str/includes? all "lll"))))
  (testing "flags"
    (is (= {:all false :limit client/list-limit} (client/list-opts [])))
    (is (= {:all true :limit 5} (client/list-opts ["--limit" "5" "--all"])))
    (is (thrown? clojure.lang.ExceptionInfo (client/list-opts ["--limit" "x"])))
    (is (thrown? clojure.lang.ExceptionInfo (client/list-opts ["--bogus"])))))

(deftest help-names-what-thread!-returns
  (let [h (client/command-help "thread!")]
    (is (str/includes? h "{:ok RESULT}"))
    (is (str/includes? h "bare string such as \"T12\"")))
  (is (some? (client/command-help ":thread")))
  (is (nil? (client/command-help "no-such"))))

(defn- opts []
  (let [root (fs/create-temp-dir {:prefix "super-cli"})]
    {:dir (str (fs/path root "controller")) :conversations (str (fs/path root "conversations")) :scan-ms 10
     :launch {:workspace! (fn [_ _] (str root)) :open! (fn [_] "buf") :land! (fn [_] {:landed nil})
              :retire! (constantly nil) :release! (constantly nil) :host-up? (constantly false)}}))

(deftest wait-survives-a-controller-restart-and-a-lost-watcher
  (let [{:keys [dir] :as o} (opts)
        call! #(client/call! dir %)
        c (super/start! o)
        stopped (atom false)]
    (try
      (call! {:command :thread! :args {:title "watched"}})
      (call! {:command :thread! :args {:title "other"}})
      (testing "nothing happens: a timeout, with a cursor to go on from"
        (let [r (client/wait! call! {:thread "T1" :timeout-s 1 :poll-ms 50})]
          (is (:timeout r))
          (is (pos-int? (:cursor r)))))
      (let [cursor (:ok (call! {:command :cursor}))
            pending (future (client/wait! call! {:threads ["T1"] :after cursor :timeout-s 20 :poll-ms 50}))]
        (Thread/sleep 200)
        (super/stop! c) (reset! stopped true)
        (Thread/sleep 300)
        (let [c2 (super/start! o)]
          (try
            (call! {:command :milestone! :args {:thread "T2" :text "elsewhere"}})
            (call! {:command :milestone! :args {:thread "T1" :text "halfway"}})
            (let [{:keys [events] :as r} (deref pending 20000 ::hung)]
              (is (not= ::hung r) "a wait running through the restart returns")
              (is (= [[:milestone "T1"]] (mapv (juxt :kind :thread) events)) "only the watched thread's")
              (testing "a watcher that lost its timer gets what it missed from its old cursor, at once"
                (let [t0 (System/currentTimeMillis)
                      again (client/wait! call! {:thread "T1" :after cursor :timeout-s 20})]
                  (is (= events (:events again)))
                  (is (< (- (System/currentTimeMillis) t0) 2000)))
                (is (:timeout (client/wait! call! {:thread "T1" :after (:cursor r) :timeout-s 1 :poll-ms 50}))
                    "and nothing twice past the new cursor")))
            (finally (super/stop! c2)))))
      (finally (when-not @stopped (super/stop! c))))))

(deftest an-event-landing-mid-poll-is-not-skipped
  ;; The log gains a T1 event and then a T2 one right after the first read, as
  ;; when commits interleave with a poll; following the cursors gets both.
  (let [log (atom [{:seq 40 :kind :milestone :thread "T9" :data {}}])
        reads (atom 0)
        call! (fn [{:keys [command args]}]
                (case command
                  :events (let [r (filterv #(and (> (:seq %) (:after args)) (or (nil? (:thread args)) (= (:thread args) (:thread %)))) @log)]
                            (when (= 1 (swap! reads inc))
                              (swap! log conj {:seq 48 :kind :milestone :thread "T1" :data {:text "a"}}
                                     {:seq 50 :kind :milestone :thread "T2" :data {:text "b"}}))
                            {:ok r})
                  :cursor {:ok (:seq (peek @log))}))
        got (loop [cursor 40 acc [] n 0]
              (let [r (client/wait! call! {:threads ["T1" "T2"] :after cursor :timeout-s 1 :poll-ms 10})]
                (if (or (:timeout r) (> n 5)) acc (recur (:cursor r) (into acc (:events r)) (inc n)))))]
    (is (= [48 50] (mapv :seq got)))))

(deftest wait-on-several-threads-misses-none
  (let [{:keys [dir] :as o} (opts)
        call! #(client/call! dir %)
        c (super/start! o)]
    (try
      (doseq [t ["a" "b" "c"]] (call! {:command :thread! :args {:title t}}))
      (let [cursor (:ok (call! {:command :cursor}))]
        (doseq [[t text] [["T1" "one"] ["T3" "unwatched"] ["T2" "two"] ["T1" "three"]]]
          (call! {:command :milestone! :args {:thread t :text text}}))
        (let [r (client/wait! call! {:threads ["T1" "T2"] :after cursor :timeout-s 10 :poll-ms 50})]
          (is (= ["one" "two" "three"] (mapv (comp :text :data) (:events r))) "every watched event, in order, none unwatched")
          (is (:timeout (client/wait! call! {:threads ["T1" "T2"] :after (:cursor r) :timeout-s 1 :poll-ms 50})))))
      (finally (super/stop! c)))))
