(ns rexmux.live-test
  "The engine against a real Rex server (testserver), run in-process as brygga
  runs it: it loads the help document, numbers its messages, picks up a
  pane's OSC 7501 status from Rex, and the effects it returns work when
  applied to Rex, as the window would."
  (:require [cheshire.core :as json]
            [clojure.test :as t :refer [deftest is]]
            [rexmux.proto :as proto]
            [rexmux.rex :as rex]
            [rexmux.sidecar :as engine]
            [rexmux.testserver :as ts]))

(def ^:dynamic *srv* nil)

(defn engine!
  "An engine on *srv*, driven as brygga drives it; returns {:send! :sent}.
  (send! MSG) numbers MSG, hands it to the engine and returns what came back
  for the window; sent holds everything the window got so far."
  []
  (let [config (engine/read-config nil)
        config (assoc config :servers [{:label "test" :address (:address *srv*)}])
        io (assoc (engine/make-io config "rexmux-test") :notify (fn [_ _]))
        state (atom (engine/initial-state config))
        tx (atom proto/sender)
        sent (atom [])
        step! (fn [f]
                (let [[s msgs] (engine/settle! io @state f)]
                  (reset! state s)
                  (swap! sent into msgs)
                  msgs))]
    {:sent sent
     :send! (fn [m] (let [[t m] (proto/stamp @tx m)]
                      (reset! tx t)
                      (step! #(engine/handle % io m))))}))

(defn apply-effect!
  "Do what the window does for a :rex/call effect, through the rex CLI."
  [[kind method args]]
  (when (= :rex/call kind)
    (let [{:keys [exit out err]} (ts/rex! *srv* "api" "call" method (json/generate-string args))]
      (if (zero? exit) (json/parse-string out true) (throw (ex-info err {:method method}))))))

(defn- wait-for-status
  "Rex's OSC 7501 records on *srv* once one is there, within MS."
  [ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (let [rs (rex/program-statuses {:address (:address *srv*)})]
        (cond (seq rs) rs
              (> (System/currentTimeMillis) deadline) (throw (ex-info "no program status" {}))
              :else (do (Thread/sleep 200) (recur)))))))

(defn- reply [msgs] (some #(when (= :reply (:op %)) %) msgs))

(deftest engine-drives-a-real-server
  (let [created (json/parse-string (:out (ts/rex! *srv* "new" "work" "--json" "--" "sh" "-c" "sleep 1; printf '\\033]7501;state=blocked:kind=question:app=pi:msg=V2hpY2ggZmlsZT8=\\033\\\\'; sleep 60")) true)
        session (:session_id created)
        block (first (:block_ids (first (:initial_windows created))))
        _ (wait-for-status 15000)
        {:keys [send! sent]} (engine!)
        hello (send! {:op :hello :client-id "client:test" :ctx {:session-id session :block-id block}})
        cat (some #(when (= :commands/changed (:op %)) %) hello)
        agents (some #(when (= :agents (:op %)) %) hello)]
    (is (< 90 (count (:commands cat))))
    (is (= [] (:conflicts cat)))
    (is (= "blocked" (:state (first (:rows agents)))))
    (is (= block (:block (first (:rows agents)))))
    (is (= (:seq cat) 1) "the engine numbers its messages from 1")
    (let [r (reply (send! {:op :commands/invoke :id 1 :command :agent/next-blocked :args {}}))]
      (is (= [:focus/block {:block block :session session :server "test"}] (first (:effects r)))))
    (let [r (reply (send! {:op :commands/invoke :id 2 :command :rex/session.new_split
                           :args {:direction "horizontal" :side "after" :layout {:block {:flavor "com.superlogical.terminal.shell"}}}}))
          result (apply-effect! (first (:effects r)))
          view (json/parse-string (:out (ts/rex! *srv* "api" "call" "session.view" (json/generate-string {:session_id session}))) true)]
      (is (= 2 (:id r)))
      (is (integer? (:revision result)))
      (is (= 2 (count (set (re-seq #"block:[0-9a-f-]+" (json/generate-string (:windows view))))))))
    (let [r (reply (send! {:op :commands/invoke :id 3 :command :rex/session.focus_direction :args {:direction "sideways"}}))]
      (is (= [[:direction]] (map :path (:invalid r)))))
    (is (apply < (map :seq @sent)) "every message the window got is numbered in order")))

(defn -main [& _]
  (let [srv (ts/start!)]
    (try
      ;; The engine's rex calls use the server's own rex, as brygga's use Home's.
      (with-redefs [rex/bin (:bin srv)]
        (binding [*srv* srv]
          (let [{:keys [fail error]} (t/run-tests 'rexmux.live-test)]
            (ts/stop! srv)
            (System/exit (if (zero? (+ fail error)) 0 1)))))
      (finally (ts/stop! srv)))))
