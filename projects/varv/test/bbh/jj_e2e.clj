(ns bbh.jj-e2e
  "The jj tab in real browsers (T260): WebKit (WebKitWebDriver and MiniBrowser
  from Guix's webkitgtk-for-gtk3) and Chrome with iPhone emulation, on the
  test-display's hidden sway (T200), against a throwaway repo. Each opens the
  inbox, checks that jj.cljs is not fetched, opens the tab, reads the graph and
  a Worker's thread, opens a change and a highlighted diff, describes it from
  the page, is refused editing the Worker's change, and undoes from the op log.
  `bb test:jj-e2e` runs it; it starts the display itself when it is not in one."
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [babashka.process :as p]
            [bbh.jj-fixture :as fx]
            [bbh.perf :as perf]
            [bbh.web :as web]
            [cheshire.core :as json]
            [clojure.string :as str]
            [org.httpkit.server :as server]))

(def ^:private login "owner@example.com")

(defn- serve!
  "The app on a free loopback port for REPO, as the phone reaches it: the
  login Tailscale adds, and the https origin it serves under."
  [repo]
  (let [port (+ 20000 (rand-int 20000))
        h (web/handler (str (fs/create-temp-dir)) (constantly login) (str (fs/create-temp-dir))
                       (constantly {}) (constantly {"demo" repo}))
        stop (server/run-server (fn [req]
                                  (h (-> req
                                         (assoc-in [:headers "tailscale-user-login"] login)
                                         (update-in [:headers "origin"] #(some-> % (str/replace #"^http:" "https:"))))))
                                {:ip "127.0.0.1" :port port})]
    {:url (str "http://127.0.0.1:" port "/") :stop stop}))

;; Drivers: {:eval (fn [js-expression] value) :go (fn [url]) :shot (fn [file]) :close (fn [])}

(defn- chrome []
  (let [port (+ 9400 (rand-int 400))
        c (#'perf/chrome! port)
        ;; The page Chrome opens with; fastbb's client drops a PUT's body (/json/new).
        target (first (filter #(= "page" (:type %)) (json/parse-string (:body (http/get (str "http://127.0.0.1:" port "/json/list"))) true)))
        {:keys [send!] :as conn} (#'perf/cdp (:webSocketDebuggerUrl target))]
    (send! "Page.enable" {})
    (send! "Runtime.enable" {})
    (send! "Emulation.setDeviceMetricsOverride" {:width 390 :height 844 :deviceScaleFactor 3 :mobile true})
    (send! "Emulation.setTouchEmulationEnabled" {:enabled true :maxTouchPoints 5})
    (send! "Emulation.setUserAgentOverride" {:userAgent @#'perf/iphone-ua})
    {:name "Chrome (iPhone emulation)"
     :eval (fn [js] (let [r (send! "Runtime.evaluate" {:expression (str "(() => (" js "))()") :returnByValue true :awaitPromise true} 10000)]
                      (get-in r [:result :value])))
     :go (fn [url] (send! "Page.navigate" {:url url}))
     :shot (fn [file] (let [{:keys [data]} (send! "Page.captureScreenshot" {:format "png"} 5000)]
                        (fs/write-bytes file (.decode (java.util.Base64/getDecoder) ^String data))))
     :close (fn [] ((:close! conn)) (#'perf/stop! c))}))

(defn- webkit-root []
  (or (System/getenv "WEBKIT_ROOT")
      (let [{:keys [out exit]} (p/shell {:out :string :err :string :continue true} "guix" "build" "webkitgtk-for-gtk3")]
        (when (zero? exit) (some #(when-not (str/ends-with? % "-doc") %) (str/split-lines (str/trim out)))))
      (throw (ex-info "No WebKitGTK: guix build webkitgtk-for-gtk3 failed" {}))))

(defn- webkit []
  (let [root (webkit-root)
        port (+ 4400 (rand-int 400))
        driver (p/process {:out :discard :err :discard} (str root "/bin/WebKitWebDriver") (str "--port=" port))
        base (str "http://127.0.0.1:" port)
        call (fn [method path & [body]]
               (let [r (http/request {:method method :uri (str base path) :throw false :timeout 60000
                                      :headers {"content-type" "application/json"}
                                      :body (when body (json/generate-string body))})]
                 (:value (json/parse-string (:body r) true))))
        _ (loop [n 100] (when (and (pos? n) (not (try (http/get (str base "/status")) (catch Exception _ nil))))
                          (Thread/sleep 100) (recur (dec n))))
        {:keys [sessionId]} (call :post "/session" {:capabilities {:alwaysMatch {"webkitgtk:browserOptions"
                                                                                  {:binary (str root "/libexec/webkit2gtk-4.1/MiniBrowser")
                                                                                   :args ["--automation"]}}}})
        s (str "/session/" sessionId)]
    (when-not sessionId (p/destroy-tree driver) (throw (ex-info "WebKitWebDriver gave no session" {})))
    ;; sway tiles the window, so it is floated at the phone's size.
    (p/shell {:continue true :out :discard :err :discard} "swaymsg" "floating enable, resize set width 390 px height 844 px")
    (call :post (str s "/window/rect") {:width 390 :height 844})
    {:name "WebKit (MiniBrowser)"
     :eval (fn [js] (call :post (str s "/execute/async")
                          {:script (str "const done = arguments[arguments.length - 1]; Promise.resolve((() => (" js "))()).then(done, e => done(String(e)));")
                           :args []}))
     :go (fn [url] (call :post (str s "/url") {:url url}))
     :shot (fn [file] (fs/write-bytes file (.decode (java.util.Base64/getDecoder) ^String (call :get (str s "/screenshot")))))
     :close (fn [] (try (call :delete s) (catch Exception _ nil)) (p/destroy-tree driver))}))

;; The walk

(defn- wait!
  "Poll JS in D until it is truthy, for up to MS; its last value."
  [d js & [ms]]
  (let [deadline (+ (System/currentTimeMillis) (or ms 20000))]
    (loop []
      (let [v (try ((:eval d) js) (catch Exception _ nil))]
        (if (or v (> (System/currentTimeMillis) deadline)) v (do (Thread/sleep 150) (recur)))))))

(defn- click-js [selector text]
  (str "(() => { const el = [...document.querySelectorAll(" (json/generate-string selector) ")]"
       ".find(e => e.textContent.trim().startsWith(" (json/generate-string text) ")); if (el) el.click(); return !!el; })()"))

(def ^:private loaded-jj
  "performance.getEntriesByType('resource').some(r => r.name.includes('/jj.cljs'))")

(defn- walk
  "Run the tab through D against a fresh repo; [[check passed? detail] ...]."
  [d shots]
  (let [{:keys [dir] :as r} (fx/repo!)
        {:keys [url stop]} (serve! dir)
        results (atom [])
        check! (fn [what v] (swap! results conj [what (boolean v) v]) v)
        shot! (fn [file]
                ;; Evidence, not a check: a headed Chrome on a display nothing
                ;; shows may never paint a frame to capture, so grim takes it.
                (try ((:shot d) file)
                     (catch Exception _
                       (p/shell {:continue true :out :discard :err :discard} "grim" file))))
        title (fn [] (fx/description dir "description(glob:'third*')"))]
    (try
      ((:go d) url)
      (check! "the inbox draws" (wait! d "document.querySelector('#app .lh a[href=\"#jj\"]') !== null"))
      (check! "the first load does not fetch jj.cljs" (not ((:eval d) loaded-jj)))
      ((:eval d) (click-js "a.link" "jj"))
      (check! "the tab lists the changes" (wait! d "document.querySelectorAll('.jrow').length >= 5"))
      (check! "jj.cljs came when the tab opened" ((:eval d) loaded-jj))
      (check! "the graph is drawn" ((:eval d) "[...document.querySelectorAll('.gr')].some(e => e.textContent.includes('○'))"))
      (check! "the Worker's change links its thread" ((:eval d) "document.querySelector('.jj-th') && document.querySelector('.jj-th').getAttribute('href') === '#T9'"))
      (check! "the working copy is marked" ((:eval d) "document.querySelector('.jrow.cur') !== null"))
      (check! "the bookmark shows" ((:eval d) "[...document.querySelectorAll('.jj-bm')].some(e => e.textContent === 'feature')"))
      (check! "nothing is wider than the phone" ((:eval d) "document.documentElement.scrollWidth <= window.innerWidth"))
      (shot! (str (fs/path shots "log.png")))
      ((:eval d) "(() => { const el = [...document.querySelectorAll('.jrow')].find(e => e.textContent.includes('third: change a')); el.click(); return true; })()")
      (check! "a change shows its description" (wait! d "document.querySelector('.jj-desc') && document.querySelector('.jj-desc').textContent.startsWith('third: change a')"))
      (check! "and its file" (wait! d "document.querySelectorAll('.jj-file').length === 1"))
      ((:eval d) "(() => { const f = document.querySelector('.jj-file'); f.open = true; return true; })()")
      (check! "the diff streams in" (wait! d "document.querySelectorAll('.jj-diff .dl.add').length === 2"))
      (check! "and is highlighted" (wait! d "document.querySelector('.jj-diff .dl span[style*=\"color\"]') !== null"))
      (shot! (str (fs/path shots "change.png")))
      ((:eval d) (click-js ".jj-acts button" "Describe"))
      (check! "Describe opens an editor" (wait! d "document.querySelector('.jj-sheet textarea') !== null"))
      ((:eval d) "(() => { const t = document.querySelector('.jj-sheet textarea'); t.value = 'third, described in the browser'; t.closest('form').requestSubmit(); return true; })()")
      (check! "the page shows the jj command before it runs"
              (wait! d "document.querySelector('.jj-cmd') && document.querySelector('.jj-cmd').textContent.startsWith(\"jj describe '--message=third, described in the browser'\")"))
      (shot! (str (fs/path shots "confirm.png")))
      ((:eval d) (click-js ".jj-sheet button.send" "Run"))
      (check! "Run says it is done" (wait! d "document.querySelector('.toast') !== null"))
      (check! "jj has the new description" (= "third, described in the browser" (fx/description dir "description(glob:'third,*')")))
      ((:go d) (str url "#jj"))
      (wait! d "document.querySelectorAll('.jrow').length >= 5")
      ((:eval d) "(() => { const el = [...document.querySelectorAll('.jrow')].find(e => e.textContent.includes('[T9]')); el.click(); return true; })()")
      (wait! d "document.querySelector('.jj-desc') && document.querySelector('.jj-desc').textContent.startsWith('[T9]')")
      ((:eval d) (click-js ".jj-acts button" "Edit"))
      (check! "editing the Worker's change is refused, naming its thread"
              (wait! d "document.querySelector('.jj-sheet .jj-refused') && document.querySelector('.jj-sheet .jj-refused').textContent.includes('T9')"))
      (check! "and Run is off" ((:eval d) "document.querySelector('.jj-sheet button.send').disabled"))
      ((:eval d) (click-js ".jj-sheet button" "Cancel"))
      ((:go d) (str url "#jj/ops"))
      (check! "the op log lists the describe" (wait! d "[...document.querySelectorAll('.jj-op')].some(e => e.textContent.includes('describe'))"))
      ((:eval d) (click-js ".jj-acts button" "Undo last"))
      (wait! d "document.querySelector('.jj-sheet button.send') && !document.querySelector('.jj-sheet button.send').disabled")
      ((:eval d) (click-js ".jj-sheet button.send" "Run"))
      (check! "undo runs" (wait! d "document.querySelector('.jj-sheet') === null"))
      (check! "jj has the old description again"
              (some #(when (= "third: change a" (title)) %) (for [i (range 50)] (do (when (pos? i) (Thread/sleep 100)) i))))
      @results
      (finally (stop)))))

(defn- in-display
  "Re-run this check inside a test display when it is not in one, and on
  Babashka when on fastbb, which has no WebSocket client for Chrome's
  DevTools (T256)."
  []
  (let [display? (System/getenv "TEST_DISPLAY")
        fastbb? (find-ns 'fastbb.impl)]
    (when (or fastbb? (not display?))
      (let [again ["bb" "--config" (System/getProperty "babashka.config") "test:jj-e2e"]
            {:keys [exit]} (apply p/shell {:continue true :extra-env {"FBB_ROUTE" "bb"}}
                                  (if display? again (into ["test-display" "--name" "bbh-jj" "--size" "1280x900" "--"] again)))]
        (System/exit exit)))))

(defn -main [& _]
  (in-display)
  (let [shots (str (fs/create-temp-dir {:prefix "bbh-jj-e2e"}))
        failed (atom 0)]
    (fx/with-jj-identity
      (fn []
        (doseq [make [webkit chrome]]
          (let [d (make)
                dir (doto (str (fs/path shots (first (str/split (str/lower-case (:name d)) #" ")))) fs/create-dirs)]
            (try
              (println (:name d))
              (doseq [[what ok v] (walk d dir)]
                (when-not ok (swap! failed inc))
                (println (if ok "  ok  " "  FAIL") what (if ok "" (pr-str v))))
              (catch Exception e
                (swap! failed inc)
                (println "  FAIL" (:name d) "stopped:" (pr-str e)))
              (finally ((:close d))))))))
    (println "screenshots:" shots)
    (System/exit (if (zero? @failed) 0 1))))
