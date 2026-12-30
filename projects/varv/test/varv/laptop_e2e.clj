(ns varv.laptop-e2e
  "The phone's Reboot laptop: headless Chrome with iPhone emulation
  opens the Laptop view, cancels once, confirms, and the request file the
  root helper acts on appears; the server then goes away, as the laptop does,
  and comes back on the same port in a new boot, and the page says the laptop
  is back, also after a reload in the middle. Then the same laptop with biogate
  at its login screen: a login refused and one approved, a reboot
  refused and one approved, against a stub biogate. `bb test:laptop-e2e` runs it;
  VARV_E2E_SHOTS names where its screenshots go."
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [varv.hermetic :as hermetic]
            [varv.machine :as machine]
            [varv.perf :as perf]
            [varv.web :as web]
            [cheshire.core :as json]
            [clojure.string :as str]
            [org.httpkit.server :as server]))

(def ^:private login "owner@example.com")

(defn- serve!
  [port]
  (let [root (str (fs/create-temp-dir {:prefix "varv-laptop-e2e"}))
        h (web/handler root (constantly login) (str (fs/create-temp-dir)) (constantly {}) (constantly {}))]
    (server/run-server (fn [req]
                         (h (-> req
                                (assoc-in [:headers "tailscale-user-login"] login)
                                (update-in [:headers "origin"] #(some-> % (str/replace #"^http:" "https:"))))))
                       {:ip "127.0.0.1" :port port})))

(defn- chrome []
  (let [port (hermetic/free-port)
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
  [d js & [ms]]
  (let [deadline (+ (System/currentTimeMillis) (or ms 20000))]
    (loop []
      (let [v (try ((:eval d) js) (catch Exception _ nil))]
        (if (or v (> (System/currentTimeMillis) deadline)) v (do (Thread/sleep 150) (recur)))))))

(defn- click! [d selector] ((:eval d) (str "document.querySelector('" selector "').click()")))

(def ^:private text "(document.querySelector('.laptop')?.textContent || '')")

(defn- walk
  [d shots]
  (let [m (str (fs/create-temp-dir {:prefix "varv-laptop-machine"}))
        f #(str (fs/path m %))
        port (hermetic/free-port)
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
      (@stop)
      (check! "down: the page says it is rebooting" (wait! d (str text ".includes('Rebooting')")))
      (shot! "4-down.png")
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

(defn- fits?
  "Whether nothing but scrolling code reaches past the phone's right edge."
  [d]
  ((:eval d) "[...document.querySelectorAll('.frame *')].every(e => e.closest('pre, code, .chips') || e.getBoundingClientRect().right <= 391)"))

(def ^:private stub-biogate
  "Waits for the file `verdict`: `approve`, or the words it refuses with."
  "#!/bin/sh
cd \"$(dirname \"$0\")\"
echo \"$*\" >> calls
echo 7 > pending
while [ ! -e verdict ]; do sleep 0.05; done
v=$(cat verdict); rm -f verdict pending
[ \"$v\" = approve ] && { [ \"$7\" = login ] && printf 'STATE=active\\nDISPLAY=c2\\n' > user; exit 0; }
echo \"$v\"; exit 1
")

(defn- biogate-walk
  [d shots]
  (let [m (str (fs/create-temp-dir {:prefix "varv-laptop-biogate"}))
        f #(str (fs/path m %))
        port (+ 20000 (rand-int 20000))
        results (atom [])
        check! (fn [what v] (swap! results conj [what (boolean v) v]) v)
        shot! (fn [n] (try ((:shot d) (str (fs/path shots n))) (catch Exception _ nil)))
        says? (fn [s & [ms]] (wait! d (str text ".includes(" (pr-str s) ")") ms))
        verdict! (fn [v] (spit (f "verdict.part") v) (fs/move (f "verdict.part") (f "verdict")))
        daemon (server/run-server
                (fn [{:keys [uri]}]
                  (cond (= "/health" uri) {:status 200 :body "{\"status\":\"ok\",\"passkey_enrolled\":false,\"pending\":false}"}
                        (and (= "/api/pending" uri) (fs/exists? (f "pending")))
                        {:status 200 :body "{\"id\":7,\"action\":\"laptop\",\"risk\":\"high\",\"trust_phrase\":\"blue fox\",\"rp_id\":\"box.example.ts.net\"}"}
                        :else {:status 404 :body "{\"error\":\"no_pending\"}"}))
                {:ip "127.0.0.1" :port 0 :legacy-return-value? false})
        base (str "http://127.0.0.1:" (server/server-port daemon))
        stop (atom nil)]
    (spit (f "boot_id") "boot-one\n")
    (spit (f "stat") "btime 1765530000\n")
    (spit (f "pubkey") "key")
    (spit (f "socket") "")
    (spit (f "user") "STATE=lingering\n")
    (fs/create-dirs (f "sessions"))
    (spit (f "sessions/c2") "STATE=active\nREMOTE=0\nTYPE=wayland\nCLASS=user\n")
    (spit (f "biogate") stub-biogate)
    (fs/set-posix-file-permissions (f "biogate") "rwxr-xr-x")
    (alter-var-root #'machine/*paths*
                    (constantly {:boot-id (f "boot_id") :stat (f "stat") :log (f "system.log") :socket (f "socket")
                                 :biogate-pubkey (f "pubkey") :biogate-bin (f "biogate")
                                 :biogate-health-url (str base "/health")
                                 :elogind-user (f "user") :elogind-sessions (f "sessions")}))
    (alter-var-root #'web/*biogate-url* (constantly base))
    (reset! stop (serve! port))
    (try
      ((:go d) (str "http://127.0.0.1:" port "/"))
      (check! "the inbox says the laptop is at its login screen"
              (wait! d "document.querySelector('a.login-line')?.getBoundingClientRect().height >= 44"))
      (shot! "6-login-inbox.png")
      (click! d "a.login-line")
      (check! "the Laptop view says so too" (says? "At login screen"))
      (check! "and how to enroll the phone" (says? "sudo biogate enroll-passkey"))
      (click! d ".confirm .login")
      (check! "a login waits for approval" (says? "approval to log in"))
      (check! "with the Approve link there"
              (wait! d "document.querySelector('.laptop .bio-approve')?.href === 'https://box.example.ts.net:8446/approve/7'" 5000))
      (check! "and no second login meanwhile" (wait! d "document.querySelector('.confirm .login').disabled" 1000))
      (check! "and nothing wider than the phone" (fits? d))
      (shot! "7-login-waiting.png")
      ((:eval d) "location.hash = '#inbox'")
      (check! "the approval follows to the inbox" (wait! d "document.querySelector('.bio-banner .bio-approve') !== null"))
      (check! "and the inbox still fills the phone under it"
              (and (fits? d) ((:eval d) "document.querySelector('.list').clientHeight > 400")))
      (shot! "7b-inbox-waiting.png")
      ((:eval d) "location.hash = '#laptop'")
      (says? "approval to log in")
      (verdict! "denied on the phone")
      (check! "a refused login says why" (says? "Login failed: denied on the phone" 5000))
      (shot! "8-login-refused.png")
      (wait! d "!document.querySelector('.confirm .login').disabled")
      (click! d ".confirm .login")
      (check! "it can be asked for again" (says? "approval to log in"))
      (verdict! "approve")
      (check! "an approved login says the desktop started" (says? "Logged in: desktop session started" 5000))
      (check! "and offers no login" (wait! d "document.querySelector('.confirm .login') === null"))
      (shot! "9-logged-in.png")
      (let [reboot! (fn []
                      (wait! d "document.querySelector('.confirm .danger')?.disabled === false")
                      (click! d ".confirm .danger")
                      (says? "Reboot the laptop?")
                      (click! d ".confirm .danger")
                      (check! "a reboot waits for approval" (says? "approval to reboot")))]
        (reboot!)
        (verdict! "rate limited")
        (check! "a refused reboot says why at once, not after 90 s" (says? "Reboot failed: rate limited" 5000))
        (check! "and can be asked for again" (wait! d "document.querySelector('.confirm .danger')?.disabled === false" 3000))
        (shot! "10-reboot-refused.png")
        (reboot!)
        (@stop)
        (check! "out of reach, it takes the laptop for down" (says? "Rebooting"))
        (reset! stop (serve! port))
        (check! "in reach again, it waits for approval again, not for a reboot"
                (wait! d (str text ".includes('approval to reboot') && !" text ".includes('Rebooting')") 10000))
        (verdict! "approve")
        (check! "an approved reboot waits for the laptop to go down" (says? "waiting for the laptop to go down" 5000)))
      (@stop)
      (check! "down: the page says it is rebooting" (says? "Rebooting"))
      (spit (f "boot_id") "boot-two\n")
      (spit (f "user") "STATE=lingering\n")
      (reset! machine/pending-op nil)
      (reset! stop (serve! port))
      (check! "back at the login screen, it says so" (says? "new boot, at the login screen"))
      (shot! "11-back.png")
      (check! "biogate was asked for exactly these"
              (= (mapv #(str "exec --action root_" % " --target " (f "socket") " --args " %) ["login" "login" "reboot" "reboot"])
                 (str/split-lines (slurp (f "calls")))))
      @results
      (finally (@stop) (server/server-stop! daemon) (spit (f "verdict") "over") (fs/delete-tree m)))))

(defn -main [& _]
  (let [shots (or (System/getenv "VARV_E2E_SHOTS") (str (fs/create-temp-dir {:prefix "varv-laptop-e2e"})))
        d (chrome)
        failed (atom 0)]
    (fs/create-dirs shots)
    (try
      (println "Chrome (iPhone emulation)")
      (doseq [[what ok v] (concat (walk d shots) (biogate-walk d shots))]
        (when-not ok (swap! failed inc))
        (println (if ok "  ok  " "  FAIL") what (if ok "" (pr-str v))))
      (catch Exception e
        (swap! failed inc)
        (println "  FAIL stopped:" (pr-str e)))
      (finally ((:close d))))
    (println "screenshots:" shots)
    (System/exit (if (zero? @failed) 0 1))))
