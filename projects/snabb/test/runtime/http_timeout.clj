(require '[babashka.http-client :as http] '[clojure.string :as str]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen] '[clojure.test.check.properties :as prop])
(import '(java.net InetAddress ServerSocket) '(java.net.http HttpConnectTimeoutException HttpTimeoutException))

(def patience
  "The ms after which a wait counts as endless."
  30000)

(def stalled
  "A promise for each request the server left waiting, kept once the client has
  dropped its connection."
  (atom []))

(def reached (atom #{}))

(def sent-before-stall
  {:silent ""
   :in-status "HTTP/1.1 2"
   :in-headers "HTTP/1.1 200 OK\r\nContent-Le"
   :in-body "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nab"
   :in-chunk "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nab"})

(defn serve [socket]
  (with-open [socket socket]
    (let [in (.getInputStream socket) out (.getOutputStream socket)
          line #(loop [s ""] (let [c (.read in)] (cond (neg? c) nil (= 10 c) (str/trim s) :else (recur (str s (char c))))))
          send! (fn [s] (.write out (.getBytes ^String s)) (.flush out))]
      (loop []
        (when-let [[_ mode id] (some->> (line) (re-find #"GET /([^/]+)/(\S+)"))]
          (if (= "answers" mode)
            (do (while (seq (line)))
                (send! (str "HTTP/1.1 200 OK\r\nContent-Length: " (count id) "\r\n\r\n" id))
                (recur))
            (let [dropped (promise)]
              (swap! reached conj (keyword mode))
              (swap! stalled conj dropped)
              (try (while (seq (line)))
                   (send! (sent-before-stall (keyword mode)))
                   (.read in)
                   (catch java.io.IOException _ nil))
              (deliver dropped true))))))))

(defn outcome
  "What F gives, or the class of what it throws; :hung when it does neither."
  [f]
  (deref (future (try (f) (catch java.util.concurrent.ExecutionException e (class (ex-cause e))) (catch Throwable e (class e))))
         patience :hung))

(def gen-call
  (gen/let [mode (gen/frequency [[5 (gen/elements (vec (keys sent-before-stall)))] [2 (gen/return :answers)]])
            ms (gen/choose 1 40)
            async? gen/boolean
            throw? gen/boolean]
    {:mode mode :ms ms :async? async? :throw? throw?}))

(defn call-holds? [url client {:keys [mode ms async? throw?]}]
  (let [id (str (random-uuid))
        answers? (= :answers mode)
        start (System/nanoTime)
        got (outcome #(let [r (http/get (str url (name mode) "/" id)
                                        {:client client :async async? :throw throw? :timeout (if answers? patience ms)})]
                        (:body (if async? @r r))))
        took (quot (- (System/nanoTime) start) 1000000)]
    (swap! reached into [(if (string? got) :answers got) (if async? :async :sync) (if throw? :throw :no-throw)])
    (if answers?
      (= id got)
      ;; A connect may use up a short limit by itself; both clocks count whole ms.
      (and (#{HttpTimeoutException HttpConnectTimeoutException} got) (<= (- ms 2) took)))))

(defn holds? [url client {:keys [calls together?]}]
  (swap! reached conj (if together? :together :in-turn))
  (and (every? true? (if together?
                       (mapv deref (mapv #(future (call-holds? url client %)) calls))
                       (mapv #(call-holds? url client %) calls)))
       (every? #(deref % patience false) @stalled)))

(defn full-server
  "A port whose queue of connections no one accepts is full, so that a
  connect to it never ends."
  [server]
  (let [url (str "http://127.0.0.1:" (.getLocalPort server) "/")]
    (loop [n 0]
      (let [r (outcome #(http/get url {:timeout 50}))]
        (cond (= HttpConnectTimeoutException r) url
              (< n 50) (recur (inc n))
              :else (throw (ex-info "the queue never filled" {:last r})))))))

(def gen-connect
  (gen/let [connect (gen/choose 1 40) limited? gen/boolean]
    {:connect connect :limited? limited?}))

(defn connect-holds? [url {:keys [connect limited?]}]
  (swap! reached conj (if limited? :connect-timeout :timeout-alone))
  (= HttpConnectTimeoutException
     (outcome #(if limited?
                 (http/get url {:client (http/client {:connect-timeout connect}) :timeout patience})
                 (http/get url {:timeout connect})))))

(defn check [what n p]
  (let [r (tc/quick-check (* n (parse-long (or (System/getenv "PROPS_SCALE") "1"))) p
                          :seed (some-> (System/getenv "PROPS_SEED") parse-long) :max-size 40)]
    (println (if (:pass? r) "ok  " "FAIL") what
             (if (:pass? r) "" (pr-str {:seed (:seed r) :smallest (get-in r [:shrunk :smallest]) :result (:result r)})))
    (:pass? r)))

(let [loopback (InetAddress/getByName "127.0.0.1")
      server (ServerSocket. 0 50 loopback)
      unserved (ServerSocket. 0 1 loopback)
      url (str "http://127.0.0.1:" (.getLocalPort server) "/")
      client (http/client {})
      _ (future (while true (let [s (.accept server)] (future (serve s)))))
      full (full-server unserved)
      results [(check "a stalled answer ends as a timeout and drops its connection, and leaves other calls alone" 60
                      (prop/for-all [c (gen/hash-map :calls (gen/not-empty (gen/vector gen-call 1 6)) :together? gen/boolean)]
                        (holds? url client c)))
               (check "a connect that never ends is a connect timeout" 20
                      (prop/for-all [c gen-connect] (connect-holds? full c)))
               (check "a limit that is not positive is refused" 20
                      (prop/for-all [ms (gen/choose -5 0)]
                        (= IllegalArgumentException
                           (outcome #(http/get url {:timeout ms}))
                           (outcome #(http/client {:connect-timeout ms})))))]
      missed (remove @reached (concat (keys sent-before-stall)
                                      [HttpTimeoutException :answers :async :sync :throw :no-throw :together :in-turn :connect-timeout :timeout-alone]))]
  (when (seq missed) (println "FAIL never reached" (pr-str missed)))
  (System/exit (if (and (every? true? results) (empty? missed)) 0 1)))
