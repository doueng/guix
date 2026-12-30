(ns varv.utkik-e2e
  "The Super-Agent Desk over a real utkik daemon on a throwaway directory:
  headless Chrome with iPhone emulation opens the desk and a mission page; on
  each the round message button is shown, hit by a tap and clear of the chips,
  composer and dock, and a message sent through it reaches utkik.
  `bb test:utkik-e2e` runs it; VARV_E2E_SHOTS names where its screenshots go."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [org.httpkit.server :as server]
            [varv.hermetic :as hermetic]
            [varv.laptop-e2e]
            [varv.super :as super]
            [varv.super.client :as client]
            [varv.utkik :as utkik]
            [varv.web :as web]))

(def ^:private login "owner@example.com")

(defn- serve! [port conversations dir utkik-dir]
  (let [h (web/handler conversations (constantly login) dir (constantly {}) (constantly {}) utkik-dir)]
    (server/run-server (fn [req]
                         (h (-> req
                                (assoc-in [:headers "tailscale-user-login"] login)
                                (update-in [:headers "origin"] #(some-> % (str/replace #"^http:" "https:"))))))
                       {:ip "127.0.0.1" :port port})))

(defn- utkik! [dir]
  (let [proc (p/process {:out (fs/file dir "serve.log") :err :out
                         :extra-env {"UTKIK_DATA_DIR" dir "UTKIK_CONNECTORS" "local" "UTKIK_PORT" "0"
                                     "UTKIK_POLICY_PATH" (str (fs/path dir "policy.edn"))}}
                         ;; this checkout's daemon, not whichever utkik the PATH holds
                         (str (fs/path (System/getProperty "user.dir") ".." "utkik" "bin" "utkik")) "serve")]
    (hermetic/wait-for #(:ok (utkik/call dir :ping {})))
    proc))

(defn- stop-utkik! [proc] (p/destroy-tree proc) (deref proc 5000 nil))

(defn- decided?
  [pred]
  (boolean (some (fn [_] (hermetic/wait-for pred)) (range 3))))

(def ^:private geo
  "The round button's box, whether a tap at its middle lands on it, what of the composer,
  chips and dock overlaps it, and where the last card of the page ends when scrolled down."
  "(() => { try { const b=document.querySelector('.tell'); const r=b&&b.getBoundingClientRect(); if(!r||!r.width) return {tell:null};
  const covers=[...document.querySelectorAll('.ud-compose, .ud-chips, .dock')].filter(e=>{const q=e.getBoundingClientRect(); return q.width&&q.left<r.right&&q.right>r.left&&q.top<r.bottom&&q.bottom>r.top}).map(e=>e.className);
  const t=document.elementFromPoint(r.left+26,r.top+26);
  const body=document.querySelector('.ud-body'); body.scrollTop=1e6; const l=body.lastElementChild;
  return {tell:[r.left,r.top,r.right,r.bottom].map(Math.round), hit: !!t&&b.contains(t), covers, lastBottom:Math.round(l.getBoundingClientRect().bottom)} } catch (e) { return {err: String(e)} } })()")

(def ^:private mission
  {:id "M1" :title "Example" :phase "done" :attention "quiet" :queue []
   :runs (mapv (fn [i] {:id (str "R" i) :provider "varv" :role "impl" :status "ok" :prompt "do it" :output "line"}) (range 9))})

(defn- phone! [d w h insets]
  ((:send! d) "Emulation.setDeviceMetricsOverride" {:width w :height h :deviceScaleFactor 2 :mobile true})
  ((:send! d) "Emulation.setTouchEmulationEnabled" {:enabled true :maxTouchPoints 5})
  ((:send! d) "Emulation.setSafeAreaInsetsOverride" {:insets insets}))

(defn- tap! [d x y]
  ((:send! d) "Input.dispatchTouchEvent" {:type "touchStart" :touchPoints [{:x x :y y}]})
  ((:send! d) "Input.dispatchTouchEvent" {:type "touchEnd" :touchPoints []}))

(defn- button-ok? [{:keys [tell hit covers lastBottom]}]
  (and tell hit (empty? covers) (<= lastBottom (second tell))))

(defn- walk
  "On the desk and on a mission page of a phone: the round button is shown, a tap at its
  middle lands on it, nothing covers it, the last card scrolls clear of it, and a
  message sent through it reaches utkik."
  [d port utkik-dir shots]
  (let [results (atom [])
        check! (fn [what v] (swap! results conj [what (boolean v) v]) v)
        ev (:eval d)
        wait! (fn [js] (#'varv.laptop-e2e/wait! d js 10000))
        st utkik/state sm utkik/stream]
    (try
      (doseq [[n w h insets] [["iphone" 390 844 {:top 47 :bottom 34}] ["small" 360 640 {}]]]
        (phone! d w h insets)
        ((:go d) "about:blank")
        ((:go d) (str "http://127.0.0.1:" port "/#inbox"))
        (check! (str n ": the desk opens") (wait! "!!document.querySelector('.ud-stream') && !!document.querySelector('.ud-body') && !!document.querySelector('.tell')"))
        (let [g (ev geo)]
                    (check! (str n ": the desk has the button, hit by a tap, clear of chips, composer and dock") (and (:tell g) (:hit g) (empty? (:covers g))))
          (check! (str n ": the desk's last card ends above the button") (<= (:lastBottom g) (second (:tell g))))
          (try ((:shot d) (str (fs/path shots (str n "-desk.png")))) (catch Exception _ nil))
          (let [[l t] (:tell g)] (tap! d (+ l 26) (+ t 26))))
        (check! (str n ": a tap opens the field, focused")
                (wait! "!!document.querySelector('.say-glass') && document.activeElement === document.querySelector('.say-area')"))
        ((:send! d) "Input.insertText" {:text "status"})
        (wait! "document.querySelector('.say-area').value === 'status'")
        (ev "(document.querySelector('.say-send').click(), true)")
        (check! (str n ": sending closes the field") (wait! "!document.querySelector('.say-glass') && !!document.querySelector('.toast')"))
        (check! (str n ": the message reaches utkik")
                (decided? #(= (if (= n "iphone") 1 2) (count (filter (fn [e] (= "human" (:from e))) (:desk (:ok (utkik/state utkik-dir))))))))
        (alter-var-root #'utkik/state (fn [_] (fn [dir] (assoc-in (st dir) [:ok :missions] [mission]))))
        (alter-var-root #'utkik/stream (fn [_] (fn [& _] {:status 503})))
        ((:go d) (str "http://127.0.0.1:" port "/#utkik/m/M1"))
        (check! (str n ": the mission page opens") (wait! "!!document.querySelector('.ud-mission-head')"))
        (let [g (ev geo)]
          (check! (str n ": the mission page has the button, hit, clear, with its last card above it") (button-ok? g))
          (try ((:shot d) (str (fs/path shots (str n "-mission.png")))) (catch Exception _ nil)))
        (alter-var-root #'utkik/state (constantly st))
        (alter-var-root #'utkik/stream (constantly sm)))
      (finally (alter-var-root #'utkik/state (constantly st))
               (alter-var-root #'utkik/stream (constantly sm))))
    @results))

(defn- with-site
  [policy utkik-dir f]
  (let [dir (str (fs/create-temp-dir {:prefix "varv-utkik-e2e"}))
        conversations (str (fs/create-temp-dir {:prefix "varv-utkik-e2e-conv"}))
        c (super/start! {:dir dir :conversations conversations :scan-ms 10 :policy policy :launch {}})
        port (+ 20000 (rand-int 20000))
        stop (serve! port conversations dir utkik-dir)]
    (try (client/call! dir {:command :thread! :args {:title "A varv thread"}})
         (f port)
         (finally (stop) (super/stop! c)))))

(defn -main [& _]
  (hermetic/fixture
   (fn []
     (let [shots (or (System/getenv "VARV_E2E_SHOTS") (str (fs/create-temp-dir {:prefix "varv-utkik-e2e-shots"})))
           utkik-dir (str (fs/create-temp-dir {:prefix "varv-utkik-e2e-data"}))
           daemon (atom (utkik! utkik-dir))
           d (#'varv.laptop-e2e/chrome)
           failed (atom 0)
           report! (fn [rows] (doseq [[what ok v] rows]
                                (when-not ok (swap! failed inc))
                                (println (if ok "  ok  " "  FAIL") what (if ok "" (pr-str v)))))]
       (fs/create-dirs shots)
       (try
         (with-site {:router-enabled false} utkik-dir #(report! (walk d % utkik-dir shots)))
         (println "screenshots in" shots)
         (finally ((:close d)) (stop-utkik! @daemon)))
       (System/exit (if (zero? @failed) 0 1))))))
