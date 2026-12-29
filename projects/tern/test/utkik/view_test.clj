(ns utkik-view-test
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [tern.utkik.client :as client]
            [tern.utkik.view :as v])
  (:import [java.io BufferedReader]
           [java.net InetAddress ServerSocket]))

(defn- prop-seed [default]
  (or (some-> (System/getenv "PROP_SEED") parse-long) default))

(defn- prop-trials [n]
  (if-let [scale (some-> (System/getenv "TERN_PBT_SCALE") parse-long)]
    (* n (max 1 scale))
    (if (= "fast" (System/getenv "TEST_BUDGET"))
      (max (min n 10) (quot (+ n 3) 4))
      n)))

(defn- holds? [n p default-seed]
  (let [r (tc/quick-check (prop-trials n) p {:seed (prop-seed default-seed)})]
    (is (:pass? r)
        (str "seed=" (:seed r) " shrunk=" (pr-str (get-in r [:shrunk :smallest]))
             " replay: PROP_SEED=" (:seed r) " snabb -cp src/clj test/utkik/view_test.clj"))
    r))

(def now-ms 1800000000000)

(def reach (atom {}))
(defn- saw! [k hit] (when hit (swap! reach update k (fnil inc 0))) true)
(defn- reached? [ks]
  (doseq [k ks] (is (pos? (get @reach k 0)) (str "reach claim missed: " k " in " (pr-str @reach)))))

(defn- covers?
  "Verifies the tern.doc block coverage invariant: blocks monotonically cover
   lines [0 .. n-1] with positive heights and no gaps/overlaps."
  [blocks n-lines]
  (and (= (map #(nth % 1) blocks) (reductions + 0 (map #(nth % 2) (butlast blocks))))
       (= n-lines (reduce + 0 (map #(nth % 2) blocks)))
       (every? #(pos? (nth % 2)) blocks)))

(def gen-word
  (gen/fmap str/join (gen/vector (gen/elements "abcdefghijklmnopqrstuvwxyzABC0123456789") 1 8)))

(def gen-text
  (gen/fmap #(str/join " " %) (gen/vector (gen/one-of [gen-word (gen/elements ["[x]" "`code`" "*bold*" "a\nb"])]) 1 5)))

(def gen-provider (gen/elements [:agy :varv :claude :pi :replay]))
(def gen-attention (gen/elements [:needs-you :stuck :working :quiet :archived]))
(def gen-phase (gen/elements [:queued :planning :awaiting-approval :running :stuck :done :cancelled]))

(defn- gen-mission [i]
  (gen/let [title gen-text
            prov gen-provider
            att gen-attention
            phase gen-phase
            archived gen/boolean
            has-gate gen/boolean
            gate-open gen/boolean
            opts (gen/vector gen-word 0 3)
            q-cnt (gen/choose 0 2)
            age-s (gen/choose 0 200000)
            out-lines (gen/vector gen-word 0 4)]
    (cond-> {:id (str "M" (inc i))
             :title title
             :project "guix"
             :cwd "/home/engstrand/guix"
             :phase phase
             :attention (if archived :archived att)
             :archived archived
             :updated-at (- now-ms (* 1000 age-s))
             :runs [{:id "R1" :provider prov :role :implementer
                     :status (if (= phase :stuck) :failed :running)
                     :output (str/join "\n" out-lines)}]
             :queue (vec (for [k (range q-cnt)] {:id (str "Q" k) :text (str "follow-up " k)}))
             :timeline [{:at (- now-ms 5000) :from :utkik :text (str "started M" (inc i))}]}
      has-gate (assoc :gate {:id (str "G" (inc i))
                             :kind (if (seq opts) :choice :approval)
                             :state (if gate-open :open :resolved)
                             :version 1
                             :title (str "Decision for M" (inc i))
                             :details "Review plan before applying"
                             :spec "1. Edit\n2. Verify"
                             :options opts
                             :recommended (when (seq opts) 1)}))))

(def gen-state
  (gen/let [n (gen/choose 0 8)
            missions (apply gen/tuple (map gen-mission (range n)))
            n-desk (gen/choose 0 10)
            desk (gen/vector (gen/let [who (gen/elements [:human :utkik :system])
                                       txt gen-text
                                       mid (gen/one-of [(gen/return nil) (gen/return "M1")])]
                               {:at (- now-ms 1000) :from who :text txt :mission-id mid})
                             n-desk)
            mode (gen/elements [:off :observe :auto])
            n-agy (gen/choose 0 4)
            agy (gen/vector (gen/let [w gen-word] {:handle (str "A" w) :source :agy :status :working :title w}) n-agy)]
    (let [ms (vec missions)
          active (remove :archived ms)
          counts {:total (count ms)
                  :needs-you (count (filter #(= :needs-you (:attention %)) active))
                  :stuck (count (filter #(= :stuck (:attention %)) active))
                  :working (count (filter #(= :working (:attention %)) active))
                  :quiet (count (filter #(= :quiet (:attention %)) active))
                  :archived (count (filter :archived ms))}]
      {:seq 42
       :counts counts
       :policy {:accept-mode mode :default-provider :agy :architect-provider :agy :implementer-provider :varv}
       :providers [{:id :agy :healthy true :can-fork true}
                   {:id :varv :healthy true :can-steer true :can-workspace true}
                   {:id :claude :healthy true :can-workspace true}]
       :desk desk
       :missions ms
       :fleet-snapshot {:updated-at (- now-ms 12000) :agy agy :varv []}})))

(deftest overview-and-chat-views-doc-coverage-and-invariants
  (holds? 120
          (prop/for-all [st gen-state
                         show-arch gen/boolean
                         show-sens gen/boolean
                         fprov (gen/elements v/provider-filters)]
            (let [{ov-lines :lines ov-doc :doc ov-targets :targets}
                  (v/overview-view st {:now-ms now-ms
                                       :show-archived? show-arch
                                       :show-sensors? show-sens
                                       :filter-provider fprov})
                  {ch-lines :lines ch-doc :doc ch-targets :targets}
                  (v/chat-view st {})
                  matching (filter #(or (nil? fprov) (= fprov (keyword (v/mission-provider %)))) (:missions st))
                  active (remove :archived matching)
                  archived (filter :archived matching)
                  gated (filter v/gate-open? active)
                  row-blocks (filter #(= "row" (first %)) ov-doc)
                  mission-target-ids (set (keep (fn [[l t]] (when (and (= :mission (:kind t))
                                                                       (= "row" (first (some #(when (= l (nth % 1)) %) ov-doc))))
                                                              (:id t)))
                                                ov-targets))
                  expect-ids (set (map :id (if show-arch matching active)))]
              (saw! :has-gated (seq gated))
              (saw! :has-archived-collapsed (and (seq archived) (not show-arch)))
              (saw! :has-archived-expanded (and (seq archived) show-arch))
              (saw! :has-provider-filter (some? fprov))
              (saw! :has-conversation (seq (:desk st)))
              (saw! :cancelled-not-done
                    (some #(and (= :cancelled (:phase %)) (= :quiet (:attention %))
                                (not= :done (v/mission-tone %)))
                          (:missions st)))
              (and (covers? ov-doc (count ov-lines))
                   (covers? ch-doc (count ch-lines))
                   (every? #(not (str/includes? % "\n")) ov-lines)
                   (every? #(not (str/includes? % "\n")) ch-lines)
                   (every? #(<= 0 % (dec (count ov-lines))) (keys ov-targets))
                   (every? #(<= 0 % (dec (count ch-lines))) (keys ch-targets))
                   (= expect-ids mission-target-ids)
                   (= (count gated) (count (filter #(= "card" (first %)) ov-doc)))
                   (= (boolean (seq archived))
                      (boolean (some #(= :archived-toggle (:kind %)) (vals ov-targets))))
                   (every? #(<= (count %) 11) row-blocks))))
          20261228)
  (reached? [:has-gated :has-archived-collapsed :has-archived-expanded :has-provider-filter :has-conversation :cancelled-not-done]))

(deftest mission-view-doc-coverage-and-gate-options
  (holds? 100
          (prop/for-all [st gen-state]
            (let [m (first (:missions st))
                  mid (or (:id m) "M99")
                  {:keys [lines doc targets]} (v/mission-view st mid {:now-ms now-ms})
                  opt-blocks (filter #(= "option" (first %)) doc)
                  legend-blocks (filter #(= "legend" (first %)) doc)
                  has-rec? (and m (v/gate-open? m) (seq (get-in m [:gate :options])))]
              (saw! :missing-mission (nil? m))
              (saw! :open-gate-mission (and m (v/gate-open? m)))
              (saw! :recommended-marked (and has-rec? (some #(pos? (bit-and 1 (nth % 5))) opt-blocks)))
              (and (covers? doc (count lines))
                   (every? #(<= 0 % (dec (count lines))) (keys targets))
                   (<= (count legend-blocks) (if (and m (v/gate-open? m)) 2 1))
                   (if (and m (v/gate-open? m))
                     (= (count (get-in m [:gate :options])) (count opt-blocks))
                     (empty? opt-blocks)))))
          20261229)
  (reached? [:missing-mission :open-gate-mission :recommended-marked])
  (let [{:keys [lines doc]} (v/help-view)
        chat-doc (:doc (v/chat-view {:desk [{:at now-ms :from :utkik :text "Fleet: M4 failed yesterday"}
                                            {:at now-ms :from :utkik :text "✖ M4 failed (R4): boom"}]} {}))]
    (is (covers? doc (count lines)))
    (is (some #(= "kv" (first %)) doc))
    (is (= ["utkik" "error"] (mapv #(nth % 8) (filter #(= "progress" (first %)) chat-doc)))))
  ;; markdown from the agent must not show as literal ** / ` / ## in the chat
  (let [{:keys [lines doc]} (v/chat-view {:desk [{:at now-ms :from :utkik
                                                  :text "## Plan\nDo **this** with `code` now"}]} {})
        texts (mapv #(nth % 9) (filter #(= "progress" (first %)) doc))]
    (is (= ["Plan" "Do this with code now"] texts))
    (is (every? #(seq (nth % 10)) (filter #(= "progress" (first %)) doc)) "styled runs kept")))

;; Thin real-boundary integration test: HTTP JSON + chunked SSE against ServerSocket
(deftest http-and-chunked-sse-client-boundary
  (let [dir (str (java.nio.file.Files/createTempDirectory "utkik-client-test" (make-array java.nio.file.attribute.FileAttribute 0)))
        ss (ServerSocket. 0 50 (InetAddress/getLoopbackAddress))
        seen (atom [])
        got-sse (promise)
        st-payload {:seq 7 :counts {:total 1 :needs-you 0 :stuck 0 :working 1 :quiet 0}
                    :policy {:accept-mode "observe" :default-provider "agy"}
                    :providers [] :desk [] :missions []}]
    (spit (str dir "/port") (str (.getLocalPort ss)))
    (spit (str dir "/token") "secret-tok")
    (future
      (try
        (loop []
          (when-let [s (try (.accept ss) (catch Exception _ nil))]
            (future
              (try
                (with-open [s s
                            in (BufferedReader. (io/reader (.getInputStream s)))
                            out (.getOutputStream s)]
                  (let [req-line (.readLine in)
                        [_ meth path] (re-matches #"(\S+) (\S+) .*" (str req-line))
                        hdrs (loop [acc {}]
                               (let [l (.readLine in)]
                                 (if (or (nil? l) (= "" l))
                                   acc
                                   (let [[k v] (str/split l #":\s*" 2)]
                                     (recur (assoc acc (str/lower-case k) v))))))
                        cl (or (some-> (get hdrs "content-length") parse-long) 0)
                        cbuf (char-array cl)
                        _ (loop [off 0]
                            (when (< off cl)
                              (let [n (.read in cbuf off (- cl off))]
                                (when (pos? n) (recur (+ off n))))))
                        body (when (pos? cl) (json/parse-string (String. cbuf) true))]
                    (swap! seen conj {:meth meth :path path :auth (get hdrs "authorization") :body body})
                    (if (= "/api/events" path)
                      (let [ev (str "event: state\ndata: " (json/generate-string st-payload) "\n\n")
                            ebs (.getBytes ev "UTF-8")
                            chunk (str (Long/toHexString (alength ebs)) "\r\n" ev "\r\n0\r\n\r\n")
                            hdr "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n"]
                        (.write out (.getBytes hdr "UTF-8"))
                        (.write out (.getBytes chunk "UTF-8"))
                        (.flush out))
                      (let [resp (case path
                                   "/api/state" st-payload
                                   "/api/desk" {:reply "ok" :state st-payload}
                                   "/api/cmd" {:ok {:verdict "admit-explicit" :ticket "M1"}}
                                   {:ok true})
                            bs (.getBytes (json/generate-string resp) "UTF-8")
                            hdr (str "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " (alength bs) "\r\nConnection: close\r\n\r\n")]
                        (.write out (.getBytes hdr "UTF-8"))
                        (.write out bs)
                        (.flush out)))))
                (catch Throwable _)))
            (recur)))
        (catch Throwable _)))
    (try
      (is (= 7 (:seq (client/state! dir))))
      (is (= "ok" (:reply (client/desk! dir "status" {:source "tern"}))))
      (is (= {:ok {:verdict :admit-explicit :ticket "M1"}}
             (client/call! dir :ingest! {:text "hi"} {:id "req-1"})))
      (is (every? #(= "Bearer secret-tok" (:auth %)) @seen))
      (let [stop! (client/watch-events! dir #(deliver got-sse %) nil)]
        (try
          (is (= 7 (:seq (deref got-sse 3000 nil))))
          (finally (stop!))))
      (finally
        (.close ss)
        (doseq [f ["port" "token"]] (.delete (io/file dir f)))
        (.delete (io/file dir))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
