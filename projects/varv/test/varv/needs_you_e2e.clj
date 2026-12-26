(ns varv.needs-you-e2e
  "The phone's Needs you group (T495): a throwaway controller with a thread
  whose Worker asked a stopped question and filed three follow-ups; headless
  Chrome with iPhone emulation shows the ask and the three items, most severe
  first, then accepts one (a Worker starts on a new thread under it), defers
  one to a date and dismisses one with a reason, each leaving Needs you while
  the controller records it. Then two vents are triaged under the Vents
  filter, at a phone's and a laptop's size. Last, a message to the archived thread starts a Worker on it. `bb test:needs-you-e2e` runs it; VARV_E2E_SHOTS
  names where its screenshots go."
  (:require [babashka.fs :as fs]
            [varv.hermetic :as hermetic]
            [varv.laptop-e2e]
            [varv.super :as super]
            [varv.super.client :as client]
            [varv.super.pane :as pane]
            [varv.super.vents :as vents]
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

(defn- seed!
  [c dir opened]
  (call dir {:command :thread! :args {:title "Alt+W closes windows everywhere"}})
  (call dir {:command :thread! :args {:title "A quiet side thread"}})
  (let [w (:id (call dir {:command :start-worker! :args {:thread "T1" :workflow :investigation :brief "look" :repo (str (fs/home))}}))
        _ (hermetic/wait-for #(seq @opened))
        token (:token (last @opened))
        mailbox (fs/path (:conversations c) (str "super-" w) "mailbox")]
    (hermetic/wait-for #(seq (fs/glob mailbox "*.json")))
    (call dir {:token token :command :ask! :args {:kind :question :text "Keep Ctrl+Alt+W as an alias?" :stopped true
                                                  :options [{:id "no" :label "No"} {:id "week" :label "Yes, for a week"}]}})
    (doseq [[title sev] [["Tern flake after macro replay" :high]
                         ["Document Alt+W in the keybindings skill" :low]
                         ["Rex ignores Alt+W in copy mode" :medium]]]
      (call dir {:token token :command :file-followup!
                 :args {:title title :severity sev :why (str "Seen while fixing Alt+W: " title)
                        :brief (str "Reproduce and fix: " title)}}))))

(defn- walk [d shots]
  (let [dir (str (fs/create-temp-dir {:prefix "varv-needs-you"}))
        conversations (str (fs/create-temp-dir {:prefix "varv-needs-you-conv"}))
        ws (str (fs/create-temp-dir {:prefix "varv-needs-you-ws"}))
        opened (atom [])
        c (super/start! {:dir dir :conversations conversations :scan-ms 10
                         :launch {:workspace! (fn [_ w] (str (fs/create-dirs (fs/path ws (str (:thread w) "-" (:generation w))))))
                                  :open! (fn [spec] (swap! opened conj spec) (str "buf-" (:conversation spec)))
                                  :land! (fn [_] {:landed nil}) :retire! (constantly nil) :release! (constantly nil)}})
        port (+ 20000 (rand-int 20000))
        stop (serve! port conversations dir)
        results (atom [])
        check! (fn [what v] (swap! results conj [what (boolean v) v]) v)
        shot! (fn [n] (try ((:shot d) (str (fs/path shots n))) (catch Exception _ nil)))
        wait! #'varv.laptop-e2e/wait!
        ev (:eval d)
        fu-text "[...document.querySelectorAll('.fu')].map(e => e.querySelector('.fm').textContent.split(' ')[0])"
        state-of (fn [id] (get-in @(:state c) [:followups id]))]
    (try
      (seed! c dir opened)
      (let [s (call dir {:command :sections})]
        (spit (str (fs/path shots "tern-inbox.org")) (str (pane/header s nil) "\n" (pane/org-view s) "\n")))
      ((:go d) (str "http://127.0.0.1:" port "/"))
      (check! "Needs you heads the Inbox" (wait! d "(() => { const l = document.querySelector('.list'); const y = l.querySelector('.needs-you'); const t2 = [...l.querySelectorAll('a.row')].find(r => r.textContent.includes('quiet side')); return !!(y && t2 && (y.compareDocumentPosition(t2) & Node.DOCUMENT_POSITION_FOLLOWING)) })()"))
      (check! "no heading or count text"
              (= ["varv" ["All" "Needs you" "Backlog" "Archived"] 0 false]
                 (wait! d "(() => { const l = document.querySelector('.list'); return [l.querySelector('h1').textContent, [...l.querySelectorAll('.chip')].map(c => c.textContent), l.querySelectorAll('.sec, .fold').length, /\\d+ (need you|archived)/i.test(l.innerText)] })()")))
      (check! "it shows the open ask" (wait! d "[...document.querySelectorAll('.row .t')].some(e => e.textContent.includes('Ctrl+Alt+W'))"))
      (check! "and the high/medium follow-ups, most severe first (low goes to Backlog)" (= ["f1" "f3"] (wait! d (str "(" fu-text ").length === 2 && " fu-text))))
      (shot! "0-needs-you.png")
      (ev "location.hash = '#T1'")
      (check! "T1's page shows its three open follow-ups under the ask"
              (= 3 (wait! d "document.querySelectorAll('.body .fu').length === 3 && 3")))
      (shot! "1-thread.png")
      (ev "location.hash = ''")
      (wait! d "document.querySelector('.needs-you') !== null")
      (ev "document.querySelector('.fu .acts button').click()")
      (check! "Accept takes f1 off Needs you" (wait! d (str "!(" fu-text ").includes('f1')")))
      (check! "the controller records f1 accepted into a new thread" (hermetic/wait-for #(= :accepted (:state (state-of "f1")))))
      (let [into (get-in (state-of "f1") [:into :thread])]
        (check! (str "its thread " into " is under T1 with a Worker on the brief")
                (and into (= "T1" (get-in @(:state c) [:threads into :parent]))
                     (some #(str/includes? (str (:brief %)) "Tern flake") (vals (:workers @(:state c)))))))
      (shot! "2-accepted.png")
      (ev "[...document.querySelectorAll('.fu')].find(e => e.textContent.includes('f3')).querySelectorAll('.acts button')[1].click()")
      (check! "Defer opens a date field" (wait! d "document.querySelector('.fu form input[type=date]') !== null"))
      (ev "(() => { const i = document.querySelector('.fu form input[type=date]'); i.value = '2027-01-04'; i.dispatchEvent(new Event('input', {bubbles: true})); return true })()")
      (shot! "3-defer.png")
      (ev "document.querySelector('.fu form button.send').click()")
      (check! "Defer takes f3 off Needs you" (wait! d (str "!(" fu-text ").includes('f3')")))
      (check! "deferred until 2027-01-04" (hermetic/wait-for #(= [:deferred "2027-01-04"] ((juxt :state :until) (state-of "f3")))))
      (ev "[...document.querySelectorAll('.chip')].find(c => c.textContent === 'Backlog').click()")
      (check! "Backlog holds low-severity f2" (= ["f2"] (wait! d (str "(" fu-text ").length === 1 && " fu-text))))
      (ev "document.querySelector('.fu').querySelectorAll('.acts button')[2].click()")
      (check! "1-click Dismiss empties Backlog" (wait! d (str "(" fu-text ").length === 0")))
      (check! "f2 is dismissed" (hermetic/wait-for #(= :dismissed (:state (state-of "f2")))))
      (ev "[...document.querySelectorAll('.chip')].find(c => c.textContent === 'All').click()")
      (check! "the ask still waits" (wait! d "document.querySelector('.needs-you .row') !== null"))
      (shot! "5-triaged.png")
      (check! "no Vents filter while none is open" (= 4 (wait! d "document.querySelectorAll('.chip').length")))
      (doseq [[text thread more] [["wf attest: killing a job that was still queued for the heavy slot was recorded as a failed check and spent a visit, though the check never started. Log: /home/engstrand/.local/state/varv/workflows/20261223-224348-242-change/evidence/check.log. It should be told apart from a check that ran and failed, and the visit given back." "T1" {}]
                                  ["edit! hung past the deadline" "T2" {:kind "bug" :area "repl" :count 3}]]]
        (vents/append! dir (merge {:at "2026-12-22T10:00:00Z" :from "W1" :text text :thread thread} more)))
      (let [ids "[...document.querySelectorAll('.vent .id')].map(e => e.textContent)"
            chip "[...document.querySelectorAll('.chip')].find(c => c.textContent.startsWith('Vents'))"
            press (fn [id label] (ev (str "[...[...document.querySelectorAll('.vent')].find(e => e.querySelector('.id').textContent === '" id "').querySelectorAll('button')].find(b => b.textContent.startsWith('" label "')).click()")))
            vent (fn [id] (some #(when (= id (:id %)) %) (vents/all dir)))]
        (call dir {:command :thread! :args {:title "Something changes"}})
        (check! "the filter shows how many are open" (= "Vents 2" (wait! d (str chip "?.textContent"))))
        (ev (str chip ".click()"))
        (check! "open vents, newest first" (= ["v2" "v1"] (wait! d (str "(" ids ").length === 2 && " ids))))
        (check! "kind, area and count show" (= ["bug" "repl" "×3"] (ev "[...document.querySelectorAll('.vent')[0].querySelectorAll('.vtag')].map(e => e.textContent)")))
        (check! "nothing runs off the side" (ev "document.querySelector('.list').scrollWidth <= document.querySelector('.list').clientWidth && [...document.querySelectorAll('.vents *')].every(e => e.getBoundingClientRect().right <= innerWidth + 1)"))
        (check! "its buttons are thumb-sized" (ev "[...document.querySelectorAll('.vents button')].every(e => e.getBoundingClientRect().height >= 44)"))
        (shot! "6-vents.png")
        (press "v1" "Promote")
        (check! "a promoted vent names its follow-up and stays" (wait! d "document.querySelectorAll('.vent')[1].textContent.includes('f4 proposed')"))
        (check! "which binds whoever takes it" (= ["v1"] (vents/unsettled dir "W9" (:brief (state-of "f4")))))
        (press "v2" "Dismiss")
        (check! "Dismiss asks why" (wait! d "document.querySelector('.vent form input') !== null"))
        (ev "(() => { const i = document.querySelector('.vent form input'); i.value = 'not ours'; i.dispatchEvent(new Event('input', {bubbles: true})); return true })()")
        (shot! "7-dismiss.png")
        (ev "document.querySelector('.vent form button').click()")
        (check! "it leaves the list and the count" (= ["v1"] (wait! d (str chip ".textContent === 'Vents 1' && (" ids ").length === 1 && " ids))))
        (check! "the log says why" (= ["wontfix" "not ours"] ((juxt :status :note) (vent "v2"))))
        (ev "document.querySelector('.vmore').click()")
        (check! "closed ones show on request" (= ["v1" "v2"] (wait! d (str "(" ids ").length === 2 && " ids))))
        (shot! "8-closed.png")
        (press "v2" "Reopen")
        (check! "Reopen brings it back with its note" (hermetic/wait-for #(= ["open" "not ours"] ((juxt :status :note) (vent "v2")))))
        (check! "and the count" (wait! d (str chip ".textContent === 'Vents 2'")))
        ((:send! d) "Emulation.setDeviceMetricsOverride" {:width 1280 :height 800 :deviceScaleFactor 1 :mobile false})
        ((:send! d) "Emulation.setTouchEmulationEnabled" {:enabled false})
        ((:go d) (str "http://127.0.0.1:" port "/#T1"))
        (check! "a laptop shows the vents beside the thread" (wait! d (str "(" ids ").length === 2 && document.querySelector('.detail h1') !== null && getComputedStyle(document.querySelector('.detail')).display === 'block'")))
        (shot! "9-laptop.png"))
      (let [t1 #(call dir {:command :thread :args {:id "T1"}})
            workers (count (:workers (t1)))
            box "document.querySelector('.noted textarea')"]
        (call dir {:command :cancel! :args {:thread "T1" :reason "done with it"}})
        (hermetic/wait-for #(nil? (:worker (t1))))
        (call dir {:command :archive! :args {:thread "T1"}})
        ((:go d) (str "http://127.0.0.1:" port "/"))
        ((:go d) (str "http://127.0.0.1:" port "/#T1"))
        (check! "an archived thread takes a message" (wait! d (str box "?.placeholder === 'Message to reopen this thread'")))
        (ev (str "(() => { const i = " box "; i.value = 'Do Alt+W in Rex too'; i.dispatchEvent(new Event('input', {bubbles: true})); return true })()"))
        (shot! "10-message-archived.png")
        (ev "document.querySelector('.noted button').click()")
        (check! "which reopens it on the page once the undo has passed" (wait! d (str box "?.placeholder === 'Note to the Worker'")))
        (check! "with one more Worker on it" (hermetic/wait-for #(= (inc workers) (count (:workers (t1))))))
        (check! "which has the message as its brief" (str/starts-with? (str (:brief (last (:workers (t1))))) "Do Alt+W in Rex too"))
        (check! "and the thread is open" (nil? (:resolved-at (t1))))
        (shot! "11-reopened.png"))
      @results
      (finally (stop) (super/stop! c)))))

(defn -main [& _]
  (hermetic/fixture
   (fn []
     (let [shots (or (System/getenv "VARV_E2E_SHOTS") (str (fs/create-temp-dir {:prefix "varv-needs-you-e2e"})))
           d (#'varv.laptop-e2e/chrome)
           failed (atom 0)]
       (fs/create-dirs shots)
       (try
         (println "Chrome (iPhone emulation)")
         (doseq [[what ok v] (walk d shots)]
           (when-not ok (swap! failed inc))
           (println (if ok "  ok  " "  FAIL") what (if ok "" (pr-str v))))
         (println "screenshots in" shots)
         (finally ((:close d))))
       (System/exit (if (zero? @failed) 0 1))))))