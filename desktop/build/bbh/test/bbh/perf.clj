(ns bbh.perf
  "The app's load as the phone sees it: headless Chrome (flatpak) with iPhone
  emulation, CPU throttling and a network shaped like Tailscale from the phone,
  driven over the DevTools protocol. Reports time to first byte, first
  contentful paint, time to interactive (the inbox rows rendered by the app),
  requests and bytes by type, cold (empty cache) and warm (reload)."
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [babashka.http-client.websocket :as ws]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def network
  "Tailscale from the phone over LTE or a busy Wi-Fi: 60 ms round trip,
  10 Mbit/s down, 5 up."
  {:offline false :latency 60 :downloadThroughput (/ (* 10 1e6) 8) :uploadThroughput (/ (* 5 1e6) 8)})

(def cpu-slowdown
  "Headless Chrome on the M1 against Safari on the iPhone, and a margin."
  2)

(def ^:private iphone-ua
  "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1")

(def ^:private probe
  "Before the page runs: note when the first inbox row or empty notice that is
  not Loading appears, which is when the app is drawn and its handlers are on."
  "window.__ready = null;
   new MutationObserver((_, o) => {
     const el = document.querySelector('#app .row, #app p.empty');
     if (el && el.textContent !== 'Loading') { window.__ready = performance.now(); o.disconnect(); }
   }).observe(document, {subtree: true, childList: true, characterData: true});")

(defn- cdp
  "A DevTools connection to websocket URL: {:send! (fn [method params] result)
  :events atom}."
  [url]
  (let [ids (atom 0) waiting (atom {}) events (atom [])
        sock (ws/websocket {:uri url
                            :on-message (fn [_ data _]
                                          (let [{:keys [id] :as m} (json/parse-string (str data) true)]
                                            (if id
                                              (some-> (get @waiting id) (deliver m))
                                              (swap! events conj m))))})]
    {:events events
     :close! #(ws/close! sock)
     :send! (fn [method params & [timeout-ms]]
              (let [id (swap! ids inc) answer (promise)]
                (swap! waiting assoc id answer)
                (ws/send! sock (json/generate-string {:id id :method method :params (or params {})}))
                (let [{:keys [result error]} (deref answer (or timeout-ms 30000) {:error {:message (str method " timed out")}})]
                  (when error (throw (ex-info (str method ": " (:message error)) {})))
                  result)))}))

(defn- chrome!
  "Start headless Chrome with DevTools on PORT. Returns {:process :profile}."
  [port]
  (let [profile (str (fs/create-temp-dir {:prefix "bbh-perf-chrome-"}))
        ;; Inside test-display (T200) Chrome runs headed on its hidden sway
        ;; display, painting as on a phone; elsewhere headless.
        headed? (some? (System/getenv "TEST_DISPLAY"))
        proc (p/process {:out :discard :err :discard}
                        ;; --filesystem keeps the profile on the host's /tmp, not in Flatpak's
                        ;; private /tmp on the runtime tmpfs, where stop! cannot reach it.
                        "flatpak" "run" "--socket=wayland" (str "--filesystem=" profile) "com.google.Chrome"
                        (if headed? "--ozone-platform=wayland" "--headless=new") "--disable-gpu" "--no-first-run"
                        ;; A window sway does not show must not be frozen or throttled.
                        "--disable-renderer-backgrounding" "--disable-backgrounding-occluded-windows"
                        "--disable-background-timer-throttling"
                        "--no-default-browser-check" (str "--user-data-dir=" profile)
                        (str "--remote-debugging-port=" port) "about:blank")]
    ;; Flatpak Chrome can take many seconds to start on a busy machine.
    (loop [n 300]
      (cond (try (http/get (str "http://127.0.0.1:" port "/json/version")) (catch Exception _ nil)) nil
            (zero? n) (throw (ex-info "Chrome did not start in 30 s" {:port port}))
            :else (do (Thread/sleep 100) (recur (dec n)))))
    {:process proc :profile profile}))

(defn- stop! [{:keys [process profile]}]
  (p/destroy-tree process)
  (p/shell {:continue true :out :discard :err :discard} "pkill" "-KILL" "-f" profile)
  (fs/delete-tree profile))

(defn- kind [mime url]
  (cond (str/includes? (str url) "/api/") :api
        (str/includes? mime "javascript") :js
        (str/includes? mime "css") :css
        (str/includes? mime "html") :html
        (or (str/ends-with? url ".cljs") (str/ends-with? url ".cljc")) :cljs
        :else :other))

(defn- load-once
  "Navigate to URL and wait for the app to be ready or TIMEOUT-MS. Returns the
  timings and the requests seen."
  [{:keys [send! events]} url timeout-ms]
  (reset! events [])
  (send! "Page.navigate" {:url url})
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)
        ready (loop []
                ;; An evaluation can hang while the page navigates, so each gets a short wait.
                (let [r (try (get-in (send! "Runtime.evaluate" {:expression "window.__ready" :returnByValue true} 1000) [:result :value])
                             (catch Exception _ nil))]
                  (if (or r (> (System/currentTimeMillis) deadline)) r (do (Thread/sleep 25) (recur)))))
        _ (Thread/sleep 300)
        timing (get-in (some (fn [_] (try (send! "Runtime.evaluate"
                                           {:returnByValue true
                                            :expression "JSON.stringify({nav: performance.getEntriesByType('navigation')[0], fcp: (performance.getEntriesByName('first-contentful-paint')[0]||{}).startTime, resources: performance.getEntriesByType('resource').map(r => ({name: new URL(r.name).pathname, start: Math.round(r.startTime), end: Math.round(r.responseEnd)}))})"} 3000)
                                          (catch Exception _ (Thread/sleep 500) nil)))
                             (range 10))
                       [:result :value])
        {:keys [nav fcp resources]} (json/parse-string timing true)
        evs @events
        responses (into {} (for [{:keys [method params]} evs :when (= method "Network.responseReceived")]
                             [(:requestId params) {:url (get-in params [:response :url]) :mime (get-in params [:response :mimeType])
                                                   :cached (or (get-in params [:response :fromDiskCache]) (get-in params [:response :fromServiceWorker]))
                                                   :status (get-in params [:response :status])}]))
        sizes (into {} (for [{:keys [method params]} evs :when (= method "Network.loadingFinished")]
                         [(:requestId params) (long (:encodedDataLength params))]))
        requests (vec (for [[id r] responses] (assoc r :bytes (get sizes id 0) :kind (kind (str (:mime r)) (:url r)))))]
    {:ttfb-ms (some-> (:responseStart nav) double Math/round)
     :fcp-ms (some-> fcp double Math/round)
     :interactive-ms (some-> ready double Math/round)
     :load-ms (some-> (:loadEventEnd nav) double Math/round)
     :timeline resources
     :requests (count requests)
     :bytes (reduce + (map :bytes requests))
     :by-kind (into (sorted-map) (for [[k rs] (group-by :kind requests)] [k {:n (count rs) :bytes (reduce + (map :bytes rs))}]))
     :urls (vec (sort-by :url (map #(select-keys % [:url :status :bytes :cached]) requests)))}))

(defn measure
  "Cold and warm loads of URL as the phone: {:cold :warm}. OPTS :login is the
  Tailscale-User-Login header the app requires, :port the DevTools port."
  [url {:keys [login port runs] :or {port 9339 runs 3}}]
  (let [chrome (chrome! port)]
    (try
      (let [;; The page Chrome opens with, not /json/new: fastbb's client drops a PUT's body.
            target (first (filter #(= "page" (:type %)) (json/parse-string (:body (http/get (str "http://127.0.0.1:" port "/json/list"))) true)))
            {:keys [send!] :as c} (cdp (:webSocketDebuggerUrl target))]
        (send! "Network.enable" {})
        (send! "Page.enable" {})
        (send! "Runtime.enable" {})
        (send! "Network.emulateNetworkConditions" network)
        (send! "Emulation.setCPUThrottlingRate" {:rate cpu-slowdown})
        (send! "Emulation.setDeviceMetricsOverride" {:width 390 :height 844 :deviceScaleFactor 3 :mobile true})
        (send! "Emulation.setUserAgentOverride" {:userAgent iphone-ua})
        (when login (send! "Network.setExtraHTTPHeaders" {:headers {"Tailscale-User-Login" login}}))
        (send! "Page.addScriptToEvaluateOnNewDocument" {:source probe})
        (let [load! (fn [] (try (load-once c url 20000)
                                ;; Chrome now and then stops answering mid-navigation; once more.
                                (catch Exception _ (load-once c url 20000))))
              cold (vec (for [_ (range runs)]
                          (do (send! "Network.clearBrowserCache" {})
                              (send! "Storage.clearDataForOrigin" {:origin (str/replace url #"^(https?://[^/]+).*" "$1") :storageTypes "all"})
                              (load!))))
              _ (load!)
              warm (vec (for [_ (range runs)] (load!)))]
          ((:close! c))
          {:cold cold :warm warm}))
      (finally (stop! chrome)))))

(defn median-of
  "The median of each timing over RUNS, with the first run's sizes."
  [runs]
  (let [med (fn [k] (let [xs (sort (keep k runs))] (when (seq xs) (nth xs (quot (count xs) 2)))))]
    (merge (select-keys (first runs) [:requests :bytes :by-kind])
           (into {} (for [k [:ttfb-ms :fcp-ms :interactive-ms :load-ms]] [k (med k)])))))

(def budget
  "The phone's budget, in ms: first content and the inbox drawn and working."
  {:fcp-ms 500 :interactive-ms 1000})

(defn- tailnet-owner []
  (let [status (json/parse-string (:out (p/shell {:out :string :err :string :continue true} "tailscale" "status" "--json")) true)]
    (get-in status [:User (keyword (str (get-in status [:Self :UserID]))) :LoginName])))

(defn -main
  "bb perf [URL]: load URL (default the running site) cold and warm as the
  phone, print the medians, and exit 1 when either misses `budget`."
  [& [url]]
  (let [{:keys [cold warm]} (measure (or url "http://127.0.0.1:8766/") {:login (tailnet-owner)})
        result {:cold (dissoc (median-of cold) :timeline) :warm (dissoc (median-of warm) :timeline)}
        misses (for [[run m] result [k limit] budget :when (not (and (m k) (<= (m k) limit)))]
                 (str (name run) " " (name k) " " (m k) " > " limit))]
    (doseq [[run m] result]
      (println (format "%-5s ttfb %4s  fcp %4s  interactive %4s  load %4s ms  %d requests  %.0f KB  %s"
                       (name run) (:ttfb-ms m) (:fcp-ms m) (:interactive-ms m) (:load-ms m) (:requests m) (/ (:bytes m) 1024.0)
                       (pr-str (into {} (for [[k v] (:by-kind m)] [k (format "%d/%.0fKB" (:n v) (/ (:bytes v) 1024.0))]))))))
    (when (seq misses)
      (println "over budget:" (str/join ", " misses))
      (System/exit 1))))