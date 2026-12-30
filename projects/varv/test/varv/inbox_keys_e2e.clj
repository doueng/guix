(ns varv.inbox-keys-e2e
  "The Inbox's keys (T595): a throwaway controller with five threads; headless
  Chrome at a laptop's size presses j and k as real key events and the open
  thread moves one row of the list a press, down and back, stopping at either
  end, while j typed into the message field stays text. The page's text is
  set in JetBrains Mono, served by the site. `bb test:inbox-keys-e2e` runs it;
  VARV_E2E_SHOTS names where its screenshots go."
  (:require [babashka.fs :as fs]
            [varv.hermetic :as hermetic]
            [varv.laptop-e2e]
            [varv.super :as super]
            [varv.super.client :as client]
            [varv.web :as web]
            [clojure.string :as str]
            [org.httpkit.server :as server]))

(def ^:private login "owner@example.com")

(defn- serve! [port conversations dir]
  (let [h (web/handler conversations (constantly login) dir (constantly {}) (constantly {}))]
    (server/run-server (fn [req]
                         (h (-> req
                                (assoc-in [:headers "tailscale-user-login"] login)
                                (update-in [:headers "origin"] #(some-> % (str/replace #"^http:" "https:"))))))
                       {:ip "127.0.0.1" :port port})))

(defn- call [dir request]
  (let [{:keys [ok error] :as r} (client/call! dir request)]
    (when error (throw (ex-info (str "controller: " (pr-str r)) r)))
    ok))

(defn- press!
  [d key]
  (let [upper (str/upper-case key)
        [code vk] (case key
                    "Escape" ["Escape" 27]
                    "?" ["Slash" 191]
                    [(str "Key" upper) (int (first upper))])]
    ((:send! d) "Input.dispatchKeyEvent"
     (cond-> {:type "keyDown" :key key :code code :windowsVirtualKeyCode vk}
       (= 1 (count key)) (assoc :text key)))
    ((:send! d) "Input.dispatchKeyEvent" {:type "keyUp" :key key :code code :windowsVirtualKeyCode vk})))

(def ^:private rows "[...document.querySelectorAll('.list a.row')].map(r => r.getAttribute('href'))")
(def ^:private hash "location.hash")

(defn- walk [d shots]
  (let [dir (str (fs/create-temp-dir {:prefix "varv-inbox-keys"}))
        conversations (str (fs/create-temp-dir {:prefix "varv-inbox-keys-conv"}))
        c (super/start! {:dir dir :conversations conversations :scan-ms 10
                         :launch {:workspace! (fn [_ _] dir) :open! (constantly nil)
                                  :land! (fn [_] {:landed nil}) :retire! (constantly nil) :release! (constantly nil)}})
        port (+ 20000 (rand-int 20000))
        stop (serve! port conversations dir)
        results (atom [])
        check! (fn [what v] (swap! results conj [what (boolean v) v]) v)
        shot! (fn [n] (try ((:shot d) (str (fs/path shots n))) (catch Exception _ nil)))
        wait! #'varv.laptop-e2e/wait!
        ev (:eval d)
        at! (fn [h] (or (wait! d (str "location.hash === '" h "' && document.querySelector('.list a.row.sel')?.getAttribute('href') === '" h "'") 5000)
                        (println "    want" h "have" (ev (str "[location.hash, document.querySelector('.list a.row.sel')?.getAttribute('href'), " rows "]")))))]
    (try
      (doseq [t ["Font for the Inbox" "j and k skip a row" "A third thread" "A fourth thread" "The last thread"]]
        (call dir {:command :thread! :args {:title t}}))
      ((:send! d) "Emulation.setDeviceMetricsOverride" {:width 1280 :height 800 :deviceScaleFactor 1 :mobile false})
      ((:send! d) "Emulation.setTouchEmulationEnabled" {:enabled false})
      ((:send! d) "Emulation.setFocusEmulationEnabled" {:enabled true})
      ((:go d) (str "http://127.0.0.1:" port "/"))
      (let [order (wait! d (str "(" rows ").length === 5 && " rows))]
        (check! "the Inbox lists the five threads" (= 5 (count order)))
        (shot! "0-inbox.png")
        (press! d "j")
        (check! "j from the list opens the top row" (at! (nth order 0)))
        (press! d "j")
        (check! "a second j opens the next row, not the one after" (at! (nth order 1)))
        (press! d "j")
        (check! "a third j, the third row" (at! (nth order 2)))
        (shot! "1-third.png")
        (press! d "k")
        (check! "k goes back one row" (at! (nth order 1)))
        (doseq [_ (range 6)] (press! d "j"))
        (check! "j stops at the last row" (at! (nth order 4)))
        (doseq [_ (range 6)] (press! d "k"))
        (check! "k stops at the top row" (at! (nth order 0)))
        (check! "the rows kept their places while j and k read each thread" (= order (ev rows)))
        (check! "stepping replaced the entry: one back leaves the thread for the list"
                (do (ev "history.back()") (wait! d "location.hash === '' || location.hash === '#inbox'" 5000)))
        (wait! d "(document.querySelector('.say input').focus(), document.activeElement === document.querySelector('.say input'))" 3000)
        (press! d "j")
        (check! "j typed in the message field stays text"
                (or (and (wait! d "document.querySelector('.say input').value === 'j'" 3000)
                         (#{"" "#inbox"} (ev hash)))
                    (println "    have" (ev "[location.hash, document.querySelector('.say input').value, document.activeElement.tagName]"))))
        (ev "document.activeElement.blur()")
        (press! d "?")
        (check! "? opens the floating keybinding guide popup"
                (wait! d "!!document.querySelector('.help-modal')" 3000))
        (press! d "Escape")
        (check! "Escape dismisses the keybinding guide popup"
                (wait! d "!document.querySelector('.help-modal')" 3000))
        (press! d "?")
        (wait! d "!!document.querySelector('.help-modal')" 3000)
        (press! d "q")
        (check! "q dismisses the keybinding guide popup"
                (wait! d "!document.querySelector('.help-modal')" 3000)))
      (check! "the page's text is in JetBrains Mono"
              (wait! d "getComputedStyle(document.querySelector('.list a.row .t')).fontFamily.startsWith('\"JetBrains Mono\"')"))
      (check! "and the face loads, regular and bold"
              (wait! d "document.fonts.ready.then(() => document.fonts.check('16px \"JetBrains Mono\"') && document.fonts.check('bold 16px \"JetBrains Mono\"') && [...document.fonts].filter(f => f.family.includes('JetBrains') && f.status === 'loaded').length >= 1)"))
      (check! "the site serves the face itself, for a phone without it, and its CSP lets it load"
              (wait! d "Promise.all(['regular', 'bold'].map(w => new FontFace('Served ' + w, 'url(/jetbrains-mono-' + w + '.woff2)').load())).then(fs => fs.every(f => f.status === 'loaded'), () => false)"))
      (shot! "2-font.png")
      (let [fits "(() => { const h = document.querySelector('.lh'); const l = document.querySelector('.live'); return h.scrollWidth <= h.clientWidth && l.getBoundingClientRect().height < 20 })()"]
        (check! "the wider face keeps the list's header on one line" (wait! d fits 3000))
        ((:send! d) "Emulation.setDeviceMetricsOverride" {:width 390 :height 844 :deviceScaleFactor 3 :mobile true})
        (ev "location.hash = ''")
        (check! "also at a phone's width" (wait! d fits 3000))
        (shot! "3-phone.png"))
      @results
      (finally (stop) (super/stop! c)))))

(defn -main [& _]
  (hermetic/fixture
   (fn []
     (let [shots (or (System/getenv "VARV_E2E_SHOTS") (str (fs/create-temp-dir {:prefix "varv-inbox-keys-e2e"})))
           d (#'varv.laptop-e2e/chrome)
           failed (atom 0)]
       (fs/create-dirs shots)
       (try
         (println "Chrome (laptop size)")
         (doseq [[what ok v] (walk d shots)]
           (when-not ok (swap! failed inc))
           (println (if ok "  ok  " "  FAIL") what (if ok "" (pr-str v))))
         (println "screenshots in" shots)
         (finally ((:close d))))
       (System/exit (if (zero? @failed) 0 1))))))
