;; The Laptop view (T444) in headless Chrome at an iPhone's size: a reboot
;; asked for with a confirm step, the laptop gone, then back in a new boot.
(ns varv.laptop-e2e
  "The phone's Reboot laptop (T444): headless Chrome with iPhone emulation
  opens the Laptop view, cancels once, confirms, and the request file the
  root helper acts on appears; the server then goes away, as the laptop does,
  and comes back on the same port in a new boot, and the page says the laptop
  is back, also after a reload in the middle. `bb test:laptop-e2e` runs it;
  VARV_E2E_SHOTS names where its screenshots go."
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [varv.machine :as machine]
            [varv.perf :as perf]
            [varv.web :as web]
            [cheshire.core :as json]
            [clojure.string :as str]
            [org.httpkit.server :as server]))

(def ^:private login "owner@example.com")

(defn- serve!
  "The app on loopback PORT as the phone reaches it through Tailscale."
  [port]
  (let [root (str (fs/create-temp-dir {:prefix "varv-laptop-e2e"}))
        h (web/handler root (constantly login) (str (fs/create-temp-dir)) (constantly {}) (constantly {}))]
    (server/run-server (fn [req]
                         (h (-> req
                                (assoc-in [:headers "tailscale-user-login"] login)
                                (update-in [:headers "origin"] #(some-> % (str/replace #"^http:" "https:"))))))
                       {:ip "127.0.0.1" :port port})))

(defn- chrome []
  (let [port (+ 9400 (rand-int 400))
        c (#'perf/chrome! port)
        target (json/parse-string (:body (http/put (str "http://127.0.0.1:" port "/json/new?about:blank"))) true)
        {:keys [send!] :as conn} (#'perf/cdp (:webSocketDebuggerUrl target))]
    (send! "Page.enable" {})
    (send! "Runtime.enable" {})
    (send! "Emulation.setDeviceMetricsOverride" {:width 390 :height 844 :deviceScaleFactor 3 :mobile true})
    (send! "Emulation.setTouchEmulationEnabled" {:enabled true :maxTouchPoints 5})
    (send! "Emulation.setUserAgentOverride" {:userAgent @#'perf/iphone-ua})
    {:eval (fn [js] (get-in (send! "Runtime.evaluate" {:expression (str "(() => (" js "))()") :returnByValue true :awaitPromise true} 10000)
                            [:result :value]))
     :go (fn [url] (send! "Page.navigate" {:url url}))
     :send! send!
     :shot (fn [file] (let [{:keys [data]} (send! "Page.captureScreenshot" {:format "png"} 5000)]
                        (fs/write-bytes file (.decode (java.util.Base64/getDecoder) ^String data))))
     :close (fn [] ((:close! conn)) (#'perf/stop! c))}))

(defn- wait!
  "Poll JS in D until it is truthy, for up to MS; its last value."
  [d js & [ms]]
  (let [deadline (+ (System/currentTimeMillis) (or ms 20000))]
    (loop []
      (let [v (try ((:eval d) js) (catch Exception _ nil))]
        (if (or v (> (System/currentTimeMillis) deadline)) v (do (Thread/sleep 150) (recur)))))))

(defn- click! [d selector] ((:eval d) (str "document.querySelector('" selector "').click()")))

(def ^:private text "(document.querySelector('.laptop')?.textContent || '')")

(defn- walk
  "Reboot through D; [[check passed? detail] ...]."
  [d shots]
  (let [m (str (fs/create-temp-dir {:prefix "varv-laptop-machine"}))
        f #(str (fs/path m %))
        port (+ 20000 (rand-int 20000))
        url (str "http://127.0.0.1:" port "/")
        results (atom [])
        check! (fn [what v] (swap! results conj [what (boolean v) v]) v)
        shot! (fn [n] (try ((:shot d) (str (fs/path shots n))) (catch Exception _ nil)))
        stop (atom nil)]
    (spit (f "boot_id") "boot-one\n")
    (spit (f "stat") "btime 1765530000\n")
    (fs/create-dirs (f "requests"))
    (alter-var-root #'machine/*paths* (constantly {:boot-id (f "boot_id") :stat (f "stat") :requests (f "requests") :log (f "system.log")}))
    (reset! stop (serve! port))
    (try
      ((:go d) url)
      (check! "the inbox links the Laptop view" (wait! d "document.querySelector('.lh a[href=\"#laptop\"]') !== null"))
      (shot! "0-inbox.png")
      (click! d ".lh a[href=\"#laptop\"]")
      (check! "it says since when the laptop is up" (wait! d (str text ".includes('Up since')")))
      (shot! "1-laptop.png")
      (click! d ".confirm .danger")
      (check! "Reboot laptop asks first" (wait! d (str text ".includes('Reboot the laptop?')")))
      (shot! "2-confirm.png")
      (click! d ".confirm .plain")
      (check! "Cancel asks nothing" (wait! d (str "!" text ".includes('Reboot the laptop?')") 3000))
      (Thread/sleep 500)
      (check! "and leaves no request" (not (fs/exists? (f "requests/reboot"))))
      (click! d ".confirm .danger")
      (wait! d (str text ".includes('Reboot the laptop?')"))
      (click! d ".confirm .danger")
      (check! "the request file is there" (let [deadline (+ (System/currentTimeMillis) 5000)]
                                             (loop [] (or (fs/exists? (f "requests/reboot"))
                                                          (if (< (System/currentTimeMillis) deadline) (do (Thread/sleep 100) (recur)) false)))))
      (check! "the page waits for the laptop to go down" (wait! d (str text ".includes('waiting for the laptop to go down')")))
      (shot! "3-asked.png")
      ;; The laptop goes down.
      (@stop)
      (check! "down: the page says it is rebooting" (wait! d (str text ".includes('Rebooting')")))
      (shot! "4-down.png")
      ;; ... and comes back in a new boot, logged in, so varv answers again.
      (spit (f "boot_id") "boot-two\n")
      (reset! stop (serve! port))
      ((:eval d) "location.reload()")
      (check! "after a reload while down, it still knows to wait"
              (wait! d (str text ".includes('Back')") 20000))
      (shot! "5-back.png")
      (check! "back: the page says so" (wait! d (str text ".includes('new boot')")))
      (check! "and offers another reboot" (wait! d "document.querySelector('.confirm .danger') !== null"))
      @results
      (finally (@stop) (fs/delete-tree m)))))

(defn -main [& _]
  (let [shots (or (System/getenv "VARV_E2E_SHOTS") (str (fs/create-temp-dir {:prefix "varv-laptop-e2e"})))
        d (chrome)
        failed (atom 0)]
    (fs/create-dirs shots)
    (try
      (println "Chrome (iPhone emulation)")
      (doseq [[what ok v] (walk d shots)]
        (when-not ok (swap! failed inc))
        (println (if ok "  ok  " "  FAIL") what (if ok "" (pr-str v))))
      (catch Exception e
        (swap! failed inc)
        (println "  FAIL stopped:" (pr-str e)))
      (finally ((:close d))))
    (println "screenshots:" shots)
    (System/exit (if (zero? @failed) 0 1))))
