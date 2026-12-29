(ns varv.utkik-e2e
  "The Utkik tab over a real utkik daemon on a throwaway directory:
  headless Chrome with iPhone emulation lists the sections, picks, answers,
  approves, accepts and dismisses, reads evidence, and hears changes made
  elsewhere, also across a restart of the daemon. Then a controller whose
  policy has :router-enabled false opens on utkik without the Router's parts.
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
                        "utkik" "serve")]
    (hermetic/wait-for #(:ok (utkik/call dir :ping {})))
    proc))

(defn- stop-utkik! [proc] (p/destroy-tree proc) (deref proc 5000 nil))

(defn- ok! [dir command args]
  (let [{:keys [ok] :as r} (utkik/call dir command args)]
    (when-not ok (throw (ex-info (str command ": " (pr-str r)) r)))
    ok))

(defn- seed! [dir]
  (let [evidence (str (fs/path dir "evidence.log"))]
    (spit evidence "disk 97% full\n")
    (doseq [[id title cards] [["choice" "Which retry policy" [{:kind :choice :severity :high :text "Keep the old retries?" :options ["Keep" "Drop"] :recommended 1}]]
                              ["draft" "A reply for Mia" [{:kind :choice :severity :medium :text "When do we meet?" :options ["Mon" "Tue"]}]]
                              ["plan" "A design to approve" [{:kind :approval :severity :high :text "Ship the new inbox?" :details "Two files change." :blocking true}]]
                              ["disk" "/ is almost full" [{:kind :triage :severity :high :text "5.5 GB free" :evidence evidence}]]
                              ["quiet" "Nothing to do here" []]]]
      (ok! dir :upsert-thread! {:source :obs :external-id id :title title :cards cards :work-state :idle
                                :final (str "The **last** word on " id)}))))

(defn- decided?
  [pred]
  (boolean (some (fn [_] (hermetic/wait-for pred)) (range 3))))

(defn- walk [d port utkik-dir daemon shots]
  (let [results (atom [])
        check! (fn [what v] (swap! results conj [what (boolean v) v]) v)
        shot! (fn [n] (try ((:shot d) (str (fs/path shots n))) (catch Exception _ nil)))
        ev (:eval d)
        wait! (fn [js] (#'varv.laptop-e2e/wait! d js 10000))
        press! (fn [label] (ev (str "(() => { const b = [...document.querySelectorAll('.detail button')].find(b => b.textContent.startsWith('" label "') && !b.disabled); b?.click(); return !!b })()")))
        card (fn [id] (last (:cards (:ok (utkik/call utkik-dir :thread {:id (str "obs:" id)})))))
        state? (fn [id state] (decided? #(= state (:state (card id)))))
        open! (fn [id] (ev (str "(location.hash = '#utkik/t/' + encodeURIComponent('obs:" id "'), true)"))
                (wait! (str "document.querySelector('.detail .final')?.textContent.includes('" id "') === true")))
        titles "[...document.querySelectorAll('.uk-section .row .t')].map(e => e.textContent)"
        fits "[...document.querySelectorAll('.app *')].filter(e => !e.closest('.chips')).every(e => e.getBoundingClientRect().right <= innerWidth + 1)"]
    ((:go d) (str "http://127.0.0.1:" port "/#utkik"))
    (check! "the list shows every open thread" (wait! (str "(" titles ").length === 5")))
    (check! "live" (wait! "document.querySelector('.list .live').textContent === 'live'"))
    (check! "Needs you comes first" (= "Needs you" (ev "document.querySelector('.uk-section h2').firstChild.textContent")))
    (check! "nothing runs off the side" (ev fits))
    (shot! "1-list.png")
    (check! "the choice opens" (open! "choice"))
    (shot! "2-choice.png")
    (check! "its buttons are thumb-sized" (ev "[...document.querySelectorAll('.detail .opt, .detail .acts button')].every(e => e.getBoundingClientRect().height >= 44)"))
    (press! "Drop")
    (check! "a pick can be undone" (wait! "document.querySelector('.toast button')?.textContent === 'Undo'"))
    (ev "(document.querySelector('.toast button').click(), true)")
    (press! "Keep")
    (check! "the pick is sent" (state? "choice" :dispatched))
    (check! "and it was Keep" (some #(str/includes? (str (:text %)) "Keep") (:messages (ok! utkik-dir :thread {:id "obs:choice"}))))
    (check! "the card leaves the thread" (wait! "document.querySelector('.detail .ask') === null"))
    (open! "draft")
    (ev "(() => { const i = document.querySelector('.ask .own input'); i.value = 'Wednesday'; i.dispatchEvent(new Event('input', {bubbles: true})); document.querySelector('.ask .own button').click(); return true })()")
    (check! "an answer in words is sent" (state? "draft" :dispatched))
    (open! "disk")
    (ev "(document.querySelector('.ask details summary').click(), true)")
    (check! "evidence opens" (wait! "document.querySelector('.uk-text')?.textContent.includes('97% full') === true"))
    (shot! "3-evidence.png")
    (press! "Accept")
    (check! "the triage is accepted" (decided? #(not (#{:open :deferred} (:state (card "disk"))))))
    (open! "plan")
    (press! "Approve")
    (ok! utkik-dir :upsert-thread! {:source :obs :external-id "plan" :title "A design to approve" :cards [{:id "1" :kind :approval :severity :high :text "Ship it, version two?" :blocking true}]})
    (check! "a card changed elsewhere arrives by itself" (wait! "[...document.querySelectorAll('.ask .q')].some(e => e.textContent.includes('version two'))"))
    (shot! "4-changed.png")
    (check! "the old tap is refused, and the page says why" (wait! "document.querySelector('.detail').textContent.includes('The card changed since you saw it') && [...document.querySelectorAll('.ask button')].every(b => !b.disabled)"))
    (check! "the changed card is not approved by the old tap" (= [:open 1] [(:state (card "plan")) (count (:cards (ok! utkik-dir :thread {:id "obs:plan"})))]))
    (press! "Approve")
    (check! "but by a new one" (state? "plan" :dispatched))
    (ev "(location.hash = '#utkik', true)")
    (let [needs-you? "[...document.querySelectorAll('.uk-section')].some(s => s.querySelector('h2').firstChild.textContent === 'Needs you' && s.textContent.includes('Back in a moment'))"]
      (ok! utkik-dir :upsert-thread! {:source :obs :external-id "later" :title "Back in a moment" :work-state :idle :final "about later"
                                      :cards [{:kind :triage :severity :high :text "Look at this"}]})
      (check! "a new card needs you" (wait! needs-you?))
      (ok! utkik-dir :triage! {:thread "obs:later" :card (:id (card "later")) :decision :defer :until (+ 9000 (System/currentTimeMillis))})
      (check! "deferred, it leaves" (wait! (str "!" needs-you?)))
      (check! "and comes back when due, with no event to tell of it" (#'varv.laptop-e2e/wait! d needs-you? 30000)))
    (open! "later")
    (press! "Dismiss")
    (check! "a dismissal lands" (state? "later" :dismissed))
    (ev "(location.hash = '#utkik', true)")
    (stop-utkik! @daemon)
    (check! "the page says when utkik is down" (wait! "document.querySelector('.list .live').textContent !== 'live'"))
    (check! "and keeps the list" (ev (str "(" titles ").length > 0")))
    (shot! "5-down.png")
    (reset! daemon (utkik! utkik-dir))
    (ok! utkik-dir :upsert-thread! {:source :obs :external-id "back" :title "After the restart" :work-state :idle})
    (check! "it returns with what changed" (wait! (str "(" titles ").includes('After the restart') && document.querySelector('.list .live').textContent === 'live'")))
    ((:send! d) "Emulation.setDeviceMetricsOverride" {:width 1280 :height 800 :deviceScaleFactor 1 :mobile false})
    ((:send! d) "Emulation.setTouchEmulationEnabled" {:enabled false})
    (open! "plan")
    (check! "a laptop shows list and thread side by side"
            (wait! "['.list', '.detail'].every(s => getComputedStyle(document.querySelector(s)).display !== 'none')"))
    (shot! "6-laptop.png")
    @results))

(defn- cutover
  [d port shots]
  (let [results (atom [])
        check! (fn [what v] (swap! results conj [what (boolean v) v]) v)
        ev (:eval d)
        wait! (fn [js] (#'varv.laptop-e2e/wait! d js 10000))
        dock "[...document.querySelectorAll('.dock-tab')].map(e => e.textContent)"]
    ((:send! d) "Emulation.setDeviceMetricsOverride" {:width 390 :height 844 :deviceScaleFactor 3 :mobile true})
    ((:send! d) "Emulation.setTouchEmulationEnabled" {:enabled true :maxTouchPoints 5})
    ((:go d) (str "http://127.0.0.1:" port "/"))
    (check! "with the Router off the page opens on unified Inbox (utkik)" (wait! "document.querySelector('.uk-section') !== null && document.querySelector('.lh h1').textContent === 'Inbox'"))
    (check! "the dock has Inbox and no separate Utkik or Router" (= ["Proofroom" "Inbox" "Term" "Docs" "More"] (ev dock)))
    (check! "the dock's Inbox is lit" (= "Inbox" (ev "document.querySelector('.dock-tab[aria-current]').textContent")))
    ((:shot d) (str (fs/path shots "7-cutover.png")))
    (ev "(location.hash = '#router', true)")
    (check! "the Router's page leads to Inbox" (wait! "document.querySelector('.uk-section') !== null && document.querySelector('.router') === null"))
    (ev "(location.hash = '#inbox', true)")
    (check! "#inbox shows the unified utkik Inbox" (wait! "document.querySelector('.lh h1').textContent === 'Inbox' && document.querySelector('.uk-section') !== null"))
    (check! "without the inline Router box or top ingest bar, while the movable bubble stays on every screen"
            (and (= 0 (ev "document.querySelectorAll('.list > .say, .list > .noted').length"))
                 (= 1 (ev "document.querySelectorAll('button.tell').length"))))
    (ev "(function(){const b=document.querySelector('button.tell');const r=b.getBoundingClientRect();b.dispatchEvent(new PointerEvent('pointerdown',{bubbles:true,pointerId:1,button:0,clientX:r.left+20,clientY:r.top+20}));b.dispatchEvent(new PointerEvent('pointermove',{bubbles:true,pointerId:1,button:0,clientX:60,clientY:140}));b.dispatchEvent(new PointerEvent('pointerup',{bubbles:true,pointerId:1,button:0,clientX:60,clientY:140}));return true;})()")
    (check! "dragging the bubble moves and persists it"
            (wait! "Math.abs(document.querySelector('button.tell').getBoundingClientRect().left - 40) < 35 && localStorage.getItem('varv-tell-pos') !== null"))
    (Thread/sleep 400)
    (ev "(document.querySelector('button.tell').click(), true)")
    (check! "tapping the bubble blooms a liquid glass pane covering about a third of the screen from the bubble"
            (wait! "(function(){const g=document.querySelector('.say-glass');if(!g)return false;const r=g.getBoundingClientRect();const cs=getComputedStyle(g);const frac=r.height/window.innerHeight;return frac>=0.24&&frac<=0.45&&r.top<220&&(cs.backdropFilter||cs.webkitBackdropFilter||'').includes('blur');})()"))
    (ev "(document.querySelector('.say-close').click(), true)")
    (check! "closing shrinks and dismisses the glass pane"
            (wait! "document.querySelector('.say-glass') === null"))
    (ev "(location.hash = '#T1', true)")
    (check! "direct varv thread links still open" (wait! "document.querySelector('.detail h1') !== null"))
    ((:shot d) (str (fs/path shots "8-cutover-inbox.png")))
    ((:go d) (str "http://127.0.0.1:" port "/?again"))
    (check! "a second open, from what the phone holds, is on unified Inbox too" (wait! "document.querySelector('.uk-section') !== null"))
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
         (seed! utkik-dir)
         (with-site {} utkik-dir #(report! (walk d % utkik-dir daemon shots)))
         (with-site {:router-enabled false} utkik-dir #(report! (cutover d % shots)))
         (println "screenshots in" shots)
         (finally ((:close d)) (stop-utkik! @daemon)))
       (System/exit (if (zero? @failed) 0 1))))))
