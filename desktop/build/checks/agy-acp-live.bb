#!/usr/bin/env snabb
;; utkik's :agy connector against the real agy (make verify only: it needs
;; agy's cached sign-in and reaches Google): `agy acp --process-per-session`
;; answers initialize, then session/list with sessions that carry the
;; sessionId and cwd utkik keys threads by. Never pipeline session/* before
;; initialize answers: agy then says -32000 while its sign-in loads.
(require '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

(def proc (p/process ["agy" "acp" "--process-per-session"] {:err :string}))
(def in (io/writer (:in proc)))
(def out (io/reader (:out proc)))

(defn send! [id method params]
  (.write in (str (json/generate-string {:jsonrpc "2.0" :id id :method method :params params}) "\n"))
  (.flush in))

(defn answer
  "The response to request ID within MS, skipping agy's notifications."
  [id ms]
  (let [f (future (loop []
                    (when-let [l (.readLine out)]
                      (let [m (try (json/parse-string l true) (catch Exception _ nil))]
                        (if (= id (:id m)) m (recur))))))]
    (deref f ms {:error {:message (str "no answer in " ms " ms")}})))

(defn fail! [what r]
  (println "FAIL" what (pr-str (:error r)))
  (when (= -32000 (get-in r [:error :code])) (println "     agy is not signed in: run agy acp --login"))
  (p/destroy-tree proc)
  (System/exit 1))

(send! 1 "initialize" {:protocolVersion 1
                       :clientCapabilities {:fs {:readTextFile false :writeTextFile false} :terminal false}
                       :clientInfo {:name "guix-check" :version "0"}})
(let [r (answer 1 30000)
      caps (get-in r [:result :agentCapabilities])]
  (when-not (and (= 1 (get-in r [:result :protocolVersion])) (:loadSession caps)) (fail! "initialize" r))
  (println "ok   initialize: protocol 1, loadSession" (pr-str (sort (keys (:sessionCapabilities caps))))))
(send! 2 "session/list" {})
(let [r (answer 2 30000)
      ss (get-in r [:result :sessions])]
  (when-not (and (sequential? ss) (every? #(and (string? (:sessionId %)) (string? (:cwd %))) ss)) (fail! "session/list" r))
  (println "ok   session/list:" (count ss) "sessions, each with sessionId and cwd"))
(.close in)
(p/destroy-tree proc)
(System/exit 0)
