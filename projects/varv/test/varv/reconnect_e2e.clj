(ns varv.reconnect-e2e
  "How fast the phone's page comes back after the network goes (T417):
  headless Chrome with iPhone emulation, a Tailscale-like network and a real
  controller, reached through a proxy that stands in for Tailscale and can
  refuse, black-hole (half-open, as when the phone sleeps or changes network)
  or answer 502 (tailscale serve while varv restarts). Each outage ends with a
  thread made while the page could not hear it; the time from the network
  coming back to that row on screen is the measure. Also opens the app cold,
  warm and offline. `snabb test:reconnect-e2e` runs it and fails over budget;
  VARV_E2E_SHOTS names where its screenshots go, VARV_E2E_REPORT a file for
  the numbers as EDN."
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [varv.hermetic :as hermetic]
            [varv.perf :as perf]
            [varv.super]
            [varv.super.client :as client]
            [varv.web :as web]
            [cheshire.core :as json]
            [clojure.string :as str]
            [org.httpkit.server :as server])
  (:import [java.net InetSocketAddress ServerSocket Socket]))

(def ^:private login "owner@example.com")

(def budget
  "Milliseconds from the network coming back to the thread made meanwhile
  on screen, by outage, and from opening the app to its rows."
  {:offline 1500 :blackhole 2500 :bad-gateway 3000 :open-offline 1000 :live 1500})

;; The proxy: Tailscale between the phone and the laptop.

(defn- pump!
  "Copy IN to OUT until either closes; while (FROZEN) the bytes are dropped,
  as on a link that went away without either end being told."
  [^java.io.InputStream in ^java.io.OutputStream out frozen]
  (future
    (try (let [buf (byte-array 16384)]
           (loop []
             (let [n (.read in buf)]
               (when (pos? n)
                 (when-not (frozen) (.write out buf 0 n) (.flush out))
                 (recur)))))
         (catch Exception _ nil))))

(defn- bad-gateway! [^Socket s]
  (future
    (try (let [in (.getInputStream s) buf (byte-array 8192)]
           (loop [seen ""]
             (let [n (.read in buf)]
               (when (and (pos? n) (not (str/includes? (str seen (String. buf 0 n)) "\r\n\r\n")))
                 (recur (str seen (String. buf 0 n))))))
           (.write (.getOutputStream s) (.getBytes "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"))
           (.flush (.getOutputStream s)))
         (catch Exception _ nil)
         (finally (.close s)))))

(defn- proxy!
  "A TCP proxy on a free port to TARGET-PORT. Returns {:port :mode! :stop!};
  (mode! m) switches to :pass, :refuse (nothing listens, every connection is
  closed), :blackhole (connections are taken and never answered, and the open
  ones go silent for good) or :bad-gateway (the open ones close, and every
  request is answered 502)."
  [target-port]
  (let [port (+ 20000 (rand-int 20000))
        mode (atom :pass)
        conns (atom #{})
        listener (atom nil)
        listen! (fn []
                  (let [ss (doto (ServerSocket.) (.setReuseAddress true) (.bind (InetSocketAddress. "127.0.0.1" (int port)) 200))]
                    (reset! listener ss)
                    (future
                      (try (loop []
                             (let [s (.accept ss)]
                               (case @mode
                                 :bad-gateway (bad-gateway! s)
                                 :blackhole (swap! conns conj {:client s :frozen (constantly true)})
                                 (let [up (Socket. "127.0.0.1" (int target-port))
                                       dead (atom false)
                                       c {:client s :up up :dead dead :frozen #(deref dead)}]
                                   (swap! conns conj c)
                                   (pump! (.getInputStream s) (.getOutputStream up) (:frozen c))
                                   (pump! (.getInputStream up) (.getOutputStream s) (:frozen c))))
                               (recur)))
                           (catch Exception _ nil)))))
        close-all! (fn [] (doseq [{:keys [client up]} @conns] (.close ^Socket client) (some-> ^Socket up .close)) (reset! conns #{}))]
    (listen!)
    {:port port
     :mode! (fn [m]
              (case m
                :refuse (do (.close ^ServerSocket @listener) (close-all!))
                :blackhole (doseq [{:keys [dead]} @conns] (some-> dead (reset! true)))
                ;; varv restarting: its connections close, and tailscale serve answers 502.
                :bad-gateway (close-all!)
                :pass nil)
              (when (and (#{:pass :bad-gateway :blackhole} m) (.isClosed ^ServerSocket @listener)) (listen!))
              (reset! mode m))
     :stop! (fn [] (.close ^ServerSocket @listener) (close-all!))}))

;; The laptop: a controller and the site.

(defn- controller!
  "A controller in a temporary directory with N threads."
  [n]
  (let [dir (str (fs/create-temp-dir {:prefix "varv-reconnect-super"}))
        conversations (str (fs/create-temp-dir {:prefix "varv-reconnect-conv"}))
        c (varv.super/start! {:dir dir :conversations conversations :scan-ms 50
                              :launch {:workspace! (fn [_ w] (str (fs/create-dirs (fs/path dir "ws" (:thread w)))))
                                       :open! (constantly "buf") :retire! (constantly nil) :release! (constantly nil)}})]
    (dotimes [i n]
      (client/call! dir {:command :thread! :args {:title (str "Thread " i ": a title about as long as the ones the person writes")}}))
    c))

(defn- site!
  "The site for controller C on a free port, as the laptop serves it: the
  login Tailscale adds, and a ping on the stream. Returns {:port :stop!}."
  [c]
  (let [port (+ 20000 (rand-int 20000))
        h (web/handler (:conversations c) (constantly login) (:dir c) (constantly {}) (constantly {}))
        stop (server/run-server #(h (assoc-in % [:headers "tailscale-user-login"] login)) {:ip "127.0.0.1" :port port})
        stop-pings (web/ping! (:dir c))]
    {:port port :stop! (fn [] (stop-pings) (stop))}))

;; The phone.

(defn- chrome []
  (let [port (+ 9400 (rand-int 400))
        c (#'perf/chrome! port)
        target (json/parse-string (:body (http/put (str "http://127.0.0.1:" port "/json/new?about:blank"))) true)
        {:keys [send!] :as conn} (#'perf/cdp (:webSocketDebuggerUrl target))]
    (send! "Page.enable" {})
    (send! "Runtime.enable" {})
    (send! "Network.enable" {})
    (send! "Network.emulateNetworkConditions" perf/network)
    (send! "Emulation.setCPUThrottlingRate" {:rate perf/cpu-slowdown})
    (send! "Emulation.setDeviceMetricsOverride" {:width 390 :height 844 :deviceScaleFactor 3 :mobile true})
    (send! "Emulation.setTouchEmulationEnabled" {:enabled true :maxTouchPoints 5})
    (send! "Emulation.setUserAgentOverride" {:userAgent @#'perf/iphone-ua})
    {:send! send!
     :eval (fn [js] (get-in (send! "Runtime.evaluate" {:expression (str "(() => (" js "))()") :returnByValue true :awaitPromise true} 10000)
                            [:result :value]))
     :online! (fn [on?] (send! "Network.emulateNetworkConditions" (assoc perf/network :offline (not on?))))
     :shot (fn [file] (let [{:keys [data]} (send! "Page.captureScreenshot" {:format "png"} 5000)]
                        (fs/write-bytes file (.decode (java.util.Base64/getDecoder) ^String data))))
     :close (fn [] ((:close! conn)) (#'perf/stop! c))}))

(defn- wait-ms
  "Poll JS in D every 20 ms until it is truthy, for up to MS: the ms it took,
  or nil."
  [d js ms]
  (let [t0 (System/currentTimeMillis)]
    (loop []
      (let [v (try ((:eval d) js) (catch Exception _ nil))
            dt (- (System/currentTimeMillis) t0)]
        (cond v dt
              (> dt ms) nil
              :else (do (Thread/sleep 20) (recur)))))))

(defn- row-js [title]
  (str "[...document.querySelectorAll('.row .t')].some(e => e.textContent.includes(" (json/generate-string title) "))"))

(def ^:private api-bytes
  "Bytes of API answers the page took since performance mark `restored`."
  "(() => { const t = performance.getEntriesByName('restored').pop()?.startTime || 0;
     const rs = performance.getEntriesByType('resource').filter(r => r.startTime >= t && r.name.includes('/api/'));
     return {n: rs.length, bytes: rs.reduce((a, r) => a + r.encodedBodySize, 0)}; })()")

(defn- outage!
  "Take the network away the way KIND does for OUT-MS, make a thread while it
  is gone, bring it back, and time the row's arrival. Returns {:ms :api}."
  [d c proxy kind out-ms]
  (let [title (str "Made while " (name kind) " " (System/currentTimeMillis))]
    ((:eval d) "performance.clearResourceTimings() || true")
    (case kind
      :offline (do ((:online! d) false) ((:mode! proxy) :refuse))
      :blackhole ((:mode! proxy) :blackhole)
      :bad-gateway ((:mode! proxy) :bad-gateway))
    (Thread/sleep 1000)
    (client/call! (:dir c) {:command :thread! :args {:title title}})
    (Thread/sleep (max 0 (- out-ms 1000)))
    (let [unseen ((:eval d) (str "!" (row-js title)))]
      ((:mode! proxy) :pass)
      (case kind
        :offline ((:online! d) true)
        ;; The phone wakes: Safari tells the page it is visible again.
        :blackhole ((:eval d) "(Object.defineProperty(document, 'visibilityState', {value: 'visible', configurable: true}), document.dispatchEvent(new Event('visibilitychange')), true)")
        nil)
      ((:eval d) "performance.mark('restored') && true")
      (let [ms (wait-ms d (row-js title) 40000)
            api ((:eval d) api-bytes)
            later (str "Made after " (name kind) " " (System/currentTimeMillis))]
        ;; And the stream hears the next change, so the page is live again.
        (Thread/sleep 300)
        (client/call! (:dir c) {:command :thread! :args {:title later}})
        {:ms ms :unseen-while-out unseen :api api :next-ms (wait-ms d (row-js later) 15000)}))))

(defn- open-ms
  "Open the app at URL and time its first thread row."
  [d url]
  ((:send! d) "Page.navigate" {:url url})
  (wait-ms d "document.querySelector('.row') !== null && document.readyState !== 'loading'" 15000))

(defn walk
  "Measure through D: {:open {...} :reconnect {...}}."
  [d shots]
  (let [c (controller! 300)
        site (site! c)
        proxy (proxy! (:port site))
        url (str "http://127.0.0.1:" (:port proxy) "/")
        shot! (fn [n] (try ((:shot d) (str (fs/path shots n))) (catch Exception _ nil)))]
    (try
      (let [cold (open-ms d url)
            _ (Thread/sleep 1500)
            warm (open-ms d url)
            _ (Thread/sleep 1500)
            _ (do ((:online! d) false) ((:mode! proxy) :refuse))
            offline (open-ms d url)
            _ (shot! "open-offline.png")
            _ (do ((:mode! proxy) :pass) ((:online! d) true))
            _ (open-ms d url)
            _ (wait-ms d "document.querySelector('.live:not(.off)') !== null" 10000)
            _ (Thread/sleep 1000)
            reconnect (into {} (for [kind [:offline :blackhole :bad-gateway]]
                                 (let [r (outage! d c proxy kind 8000)]
                                   (shot! (str "after-" (name kind) ".png"))
                                   (Thread/sleep 1500)
                                   [kind r])))]
        {:open {:cold cold :warm warm :offline offline} :reconnect reconnect})
      (finally ((:stop! proxy)) ((:stop! site)) (varv.super/stop! c)))))

(defn -main [& _]
  (let [shots (or (System/getenv "VARV_E2E_SHOTS") (str (fs/create-temp-dir {:prefix "varv-reconnect-e2e"})))
        d (chrome)
        failed (atom 0)]
    (fs/create-dirs shots)
    (try
      (hermetic/own-fixture
       (fn []
         (let [r (walk d shots)
               check (fn [what ms limit]
                       (let [ok (and ms (<= ms limit))]
                         (when-not ok (swap! failed inc))
                         (println (if ok "  ok  " "  FAIL") what (str (or ms "never") " ms") (str "(budget " limit ")"))))]
           (some->> (System/getenv "VARV_E2E_REPORT") (#(spit % (pr-str r))))
           (println "Chrome (iPhone emulation," (:latency perf/network) "ms," perf/cpu-slowdown "x CPU)")
           (println "  open cold" (get-in r [:open :cold]) "ms, warm" (get-in r [:open :warm]) "ms")
           (check "open while offline shows the threads it had" (get-in r [:open :offline]) (:open-offline budget))
           (doseq [[kind {:keys [ms api unseen-while-out next-ms]}] (:reconnect r)]
             (when-not unseen-while-out (swap! failed inc) (println "  FAIL" (name kind) "was not an outage"))
             (check (str "back from " (name kind) " to the new thread, " (pr-str api)) ms (budget kind))
             (check (str "  then the stream brings the next change") next-ms (:live budget))))))
      (catch Exception e
        (swap! failed inc)
        (println "  FAIL stopped:" (pr-str e)))
      (finally ((:close d))))
    (println "screenshots:" shots)
    (System/exit (if (zero? @failed) 0 1))))
