(ns socratic.e2e
  "The app in WebKit (WebKitWebDriver and MiniBrowser from Guix's
  webkitgtk-for-gtk3) at phone size, on the hidden test display (T200),
  against a throwaway server whose Claude is test/fake_claude.clj. It walks a
  tutor session, the cards it makes, a review, offline review and sync, the
  reader and progress. `bb e2e` runs it; it starts a display when not in one."
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [socratic.claude :as claude]
            [socratic.db :as db]
            [socratic.sessions :as sessions]
            [socratic.server :as server]
            [socratic.sqlite :as sq]
            [socratic.subjects :as subjects]))

(defn- webkit-root []
  (or (System/getenv "WEBKIT_ROOT")
      (let [{:keys [out exit]} (p/shell {:out :string :err :string :continue true} "guix" "build" "webkitgtk-for-gtk3")]
        (when (zero? exit) (some #(when-not (str/ends-with? % "-doc") %) (str/split-lines (str/trim out)))))
      (throw (ex-info "No WebKitGTK: guix build webkitgtk-for-gtk3 failed" {}))))

(defn webkit
  "A WebKit driver: {:eval (fn [js]) :go (fn [url]) :shot (fn [file]) :close (fn [])}.
  ENV is extra environment, such as a test display's."
  ([] (webkit {}))
  ([env]
   (let [root (webkit-root)
         port (+ 4400 (rand-int 400))
         driver (p/process {:out :discard :err :discard :extra-env env} (str root "/bin/WebKitWebDriver") (str "--port=" port))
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
     (p/shell {:continue true :out :discard :err :discard :extra-env env} "swaymsg" "floating enable, resize set width 390 px height 844 px")
     (call :post (str s "/window/rect") {:width 390 :height 844})
     {:eval (fn [js] (call :post (str s "/execute/async")
                           {:script (str "const done = arguments[arguments.length - 1]; Promise.resolve((() => (" js "))()).then(done, e => done('ERR ' + String(e)));")
                            :args []}))
      :go (fn [url] (call :post (str s "/url") {:url url}))
      :shot (fn [file] (fs/write-bytes file (.decode (java.util.Base64/getDecoder) ^String (call :get (str s "/screenshot")))))
      :close (fn [] (try (call :delete s) (catch Exception _ nil)) (p/destroy-tree driver))})))

(defn wait!
  "Poll JS in D until it is truthy, for up to MS; its last value."
  [d js & [ms]]
  (let [deadline (+ (System/currentTimeMillis) (or ms 15000))]
    (loop []
      (let [v (try ((:eval d) js) (catch Exception _ nil))]
        (if (or (and v (not (and (string? v) (str/starts-with? v "ERR ")))) (> (System/currentTimeMillis) deadline))
          v
          (do (Thread/sleep 100) (recur)))))))

(defn- q [selector] (str "document.querySelector(" (json/generate-string selector) ")"))
(defn- text-of [selector] (str "(" (q selector) "||{}).textContent"))
(defn- click-js [selector text]
  (str "(() => { const el = [...document.querySelectorAll(" (json/generate-string selector) ")]"
       ".find(e => e.textContent.trim().startsWith(" (json/generate-string text) ")); if (el) el.click(); return !!el; })()"))
(defn- set-value-js
  "Set a field's value the way typing would, so the app's input handler runs."
  [selector value]
  (str "(() => { const el = " (q selector) "; if (!el) return false; el.value = " (json/generate-string value) ";"
       "el.dispatchEvent(new Event(el.tagName === 'SELECT' ? 'change' : 'input', {bubbles: true})); return true; })()"))

(defn- serve! [data port]
  (fs/create-dirs data)
  (reset! sessions/data-override data)
  (reset! claude/program ["snabb" (str (fs/absolutize "test/fake_claude.clj"))])
  (server/start! {:port port :static-dir "release/public" :db-path (str (fs/path data "socratic.db"))}))

(defn walk
  "Run the app through D; [[check passed? detail] ...]."
  [d shots env-data]
  (let [results (atom [])
        check! (fn [what v] (swap! results conj [what (boolean v) v]) v)
        shot! (fn [n] (try ((:shot d) (str (fs/path shots (str n ".png")))) (catch Exception _ nil)))
        port (+ 21000 (rand-int 9000))
        url (str "http://127.0.0.1:" port "/")
        srv (atom (serve! env-data port))]
    (try
      ;; Home, and the time until it is interactive.
      ((:go d) url)
      (check! "home shows the subject" (wait! d (str "(" (text-of "h1") "||'').includes('Julius Caesar')")))
      (check! "interactive within 1 s of navigation" (let [t (wait! d "window.socraticReady")] (when (and (number? t) (< t 1000)) t)))
      (shot! "1-home")

      ;; A tutor session on 3.2.
      ((:go d) (str url "#/tutor"))
      (wait! d (q "select.pick"))
      ((:eval d) (set-value-js "select.pick" "3.2"))
      ((:eval d) (click-js "button.primary" "Start session"))
      (check! "the tutor's first question streams in" (wait! d (str "(" (text-of ".chat") "||'').includes('Question 1')") 20000))
      (check! "its citation shows Folger's lines, with references"
              (wait! d (str "(() => { const f = " (q ".chat .passage") "; return f && f.querySelector('figcaption').textContent === '3.2.82-83'"
                            " && f.textContent.includes('Friends, Romans, countrymen, lend me your ears.') && f.textContent.includes('82'); })()")))
      (check! "the Tutor tab is marked during a session" (wait! d "[...document.querySelectorAll('nav.tabs a.on')].map(a => a.textContent).join() === 'Tutor'"))
      (check! "the session is on the scene picked" (wait! d (str "(" (text-of "h1") "||'').startsWith('Act 3, Scene 2')")))
      (check! "the citation is drawn once, not also left as text"
              (wait! d "(() => { const c = document.querySelector('.chat').cloneNode(true); c.querySelectorAll('figcaption').forEach(f => f.remove()); return !c.textContent.includes('3.2.82'); })()"))
      (check! "the skill map comes from the hidden block, which is not shown"
              (wait! d (str "document.querySelectorAll('.skill').length === 2 && !document.body.textContent.includes('<app>')")))
      (shot! "2-session")
      ((:eval d) (set-value-js ".composer textarea" "Because he wants to seem harmless."))
      ((:eval d) (click-js ".composer button" "Send"))
      (check! "the answer gets a narrower question" (wait! d (str "(" (text-of ".chat") "||'').includes('Not quite')") 20000))
      (check! "the composer is cleared after sending" (wait! d (str "(" (q ".composer textarea") "||{}).value === ''")))
      (check! "the tutor's card is added; the one with a wrong reference is dropped"
              (wait! d (str "(" (text-of ".tray h2") "||'').startsWith('1 card added')")))
      (check! "the level rose to 1" (wait! d "[...document.querySelectorAll('.lvl')].some(e => e.textContent === '1/5')"))
      ((:eval d) (click-js ".commands button" "Progress"))
      (check! "a command button sends the skill's command" (wait! d (str "(" (text-of ".chat") "||'').includes('third repetition')") 20000))
      (shot! "3-session-card")

      ;; Review the tutor's card.
      ((:go d) (str url "#/review"))
      (check! "the card is due" (wait! d (str "(" (text-of ".front") "||'').includes('How does Antony turn')")))
      ((:eval d) (click-js "button" "Show answer"))
      (check! "the answer shows its passage" (wait! d (str "[...document.querySelectorAll('.passage figcaption')].some(e => e.textContent === '3.2.82-96')")))
      (check! "each grade shows its next interval" (wait! d "[...document.querySelectorAll('.grades .ivl')].every(e => e.textContent.length > 0)"))
      (shot! "4-review")
      ((:eval d) (click-js ".grades button" "Good"))
      (check! "the review reaches the server"
              (some (fn [_] (Thread/sleep 300) (pos? (db/review-count))) (range 30)))

      ;; Offline: stop the server, reload from the service worker, review a hand-made card, then sync.
      (check! "the service worker controls the page" (wait! d "navigator.serviceWorker && navigator.serviceWorker.ready.then(r => !!r.active)" 10000))
      ((:stop @srv))
      ((:go d) (str url "#/cards"))
      (check! "offline, the app still opens from the service worker" (wait! d (str "(" (text-of "h1") "||'') === 'Cards'") 10000))
      ((:eval d) (click-js "button.primary" "Add"))
      (wait! d (q "textarea"))
      ((:eval d) (set-value-js "textarea" "Who says 'Et tu, Brutė?'"))
      ((:eval d) (str "(() => { const t = document.querySelectorAll('textarea')[1]; t.value = 'Caesar, as Brutus stabs him'; t.dispatchEvent(new Event('input', {bubbles: true})); return true })()"))
      ((:eval d) (str "(() => { const t = document.querySelector('main input'); t.value = '3.1.85'; t.dispatchEvent(new Event('input', {bubbles: true})); return true })()"))
      (check! "a hand-made card cites a checked passage" (wait! d "[...document.querySelectorAll('.passage figcaption')].some(e => e.textContent === '3.1.85')"))
      ((:eval d) (click-js "button.primary" "Save"))
      ((:go d) (str url "#/review"))
      (check! "offline, the new card is due" (wait! d (str "(" (text-of ".front") "||'').includes('Et tu')")))
      ((:eval d) (click-js "button" "Show answer"))
      (wait! d (q ".grades"))
      ((:eval d) (click-js ".grades button" "Again"))
      (check! "offline, the review waits in the outbox"
              (zero? (:n (first (sq/query (str (fs/path env-data "socratic.db")) ["select count(*) as n from review_logs where rating = 1"])))))
      (reset! srv (serve! env-data port))
      ((:eval d) "window.dispatchEvent(new Event('online'))")
      (check! "back online, the outbox reaches the server"
              (some (fn [_] (Thread/sleep 300) (= 2 (db/review-count))) (range 40)))
      (check! "and so does the hand-made card" (some #(str/includes? (:front %) "Et tu") (:cards (db/changes-since 0))))

      ;; Reader and progress.
      ((:go d) (str url "#/read"))
      (wait! d (q "select.pick"))
      ((:eval d) (set-value-js "select.pick" "3.2"))
      (wait! d "(document.querySelector('.text')||{}).textContent.includes('Friends, Romans')")
      ((:eval d) "(() => { const ls = [...document.querySelectorAll('.text .line')]; ls.find(l => l.textContent.startsWith('82')).click(); return true })()")
      ((:eval d) "(() => { const ls = [...document.querySelectorAll('.text .line')]; ls.find(l => l.textContent.startsWith('84')).click(); return true })()")
      (check! "selecting lines names the passage" (wait! d (str "(" (text-of ".selbar span") "||'') === '3.2.82-84'")))
      (shot! "5-read")
      ((:go d) (str url "#/progress"))
      (check! "progress shows the cards, a forecast and the scheduler"
              (wait! d "document.querySelectorAll('svg.chart').length === 2 && document.body.textContent.includes('FSRS-7')"))
      (shot! "6-progress")

      ;; A second subject: the guide to this laptop, with its starter deck, figures and a session.
      ((:go d) url)
      (wait! d (q ".subjects button"))
      ((:eval d) (click-js ".subjects button" "Your laptop"))
      (check! "Home switches to the laptop guide" (wait! d (str "(" (text-of "h1") "||'') === 'Your laptop'")))
      (let [n (count (:cards (subjects/subject "laptop")))]
        (check! "it offers its starter deck" (wait! d (str "(" (text-of ".starter p") "||'').startsWith('" n " starter cards')")))
        (shot! "7-laptop-home")
        ((:eval d) (click-js ".starter button" "Add them"))
        ;; The day's 20 new cards are shared by every subject, and the play's walk started 2 today.
        (check! "the starter cards are due, up to the day's new-card limit"
                (wait! d (str "!" (q ".starter") " && (" (text-of ".big strong") "||'') === '18'")))
        (check! "and they reach the server"
                (some (fn [_] (Thread/sleep 300) (= n (count (filter #(= "laptop" (:subject %)) (:cards (db/changes-since 0))))))
                      (range 40))))
      ((:go d) (str url "#/review"))
      (check! "a starter card is a guide card" (wait! d (str "['concept','mechanism','design','fact'].includes(" (text-of ".meta .kind") ")")))
      ((:eval d) (click-js "button" "Show answer"))
      (check! "its answer shows the guide's lines" (wait! d "document.querySelectorAll('.back ~ .passage figcaption, .passage figcaption').length > 0 && !document.querySelector('.passage.missing')"))
      (shot! "8-laptop-review")
      ((:go d) (str url "#/read"))
      (wait! d (q "select.pick"))
      ((:eval d) (set-value-js "select.pick" "1.3"))
      (check! "the reader draws a figure as a diagram" (wait! d "(document.querySelector('.text pre.lt')||{}).textContent?.includes('one 16 GB pool')"))
      (check! "and marks the questions" (wait! d "document.querySelectorAll('.text .line.question').length >= 2"))
      (check! "nothing in the guide's reader is wider than the phone"
              (let [v ((:eval d) (str "(() => { const w = document.documentElement.clientWidth;"
                                      " if (document.documentElement.scrollWidth <= w) return true;"
                                      " return [...document.querySelectorAll('main *')].filter(e => e.getBoundingClientRect().right > w + 1)"
                                      ".slice(0, 5).map(e => e.tagName + '.' + e.className + ' ' + Math.round(e.getBoundingClientRect().right)).join('; '); })()"))]
                (or (true? v) (do (println "  wider than the phone:" v) false))))
      (shot! "9-laptop-read")
      ((:go d) (str url "#/tutor"))
      (check! "a guide is focused by section and chapter, with no characters"
              (wait! d "[...document.querySelectorAll('.seg button')].map(b => b.textContent).join() === 'Section,Chapter,Theme,Whole guide'"))
      ((:eval d) (set-value-js "select.pick" "5.4"))
      ((:eval d) (click-js "button.primary" "Start session"))
      (check! "the session is on the section picked" (wait! d (str "(" (text-of "h1") "||'').startsWith('Chapter 5, Section 4: The pink bug')") 20000))
      (check! "the tutor's citation shows the guide's lines"
              (wait! d (str "(() => { const f = " (q ".chat .passage") "; return f && f.querySelector('figcaption').textContent === '5.4.2-3'"
                            " && f.textContent.includes('#FF00FF'); })()") 20000))
      (shot! "10-laptop-session")
      @results
      (catch Exception e
        (shot! "stopped")
        (conj @results ["the walk went on to the end" false (ex-message e)]))
      (finally (try ((:stop @srv)) (catch Exception _ nil))))))

(defn- in-display []
  (when-not (System/getenv "TEST_DISPLAY")
    (let [{:keys [exit]} (p/shell {:continue true} "test-display" "--name" "socratic-e2e" "--size" "390x844" "--" "snabb" "-m" "socratic.e2e")]
      (System/exit exit))))

(defn -main [& _]
  (in-display)
  (let [shots (str (fs/create-temp-dir {:prefix "socratic-e2e"}))
        data (str (fs/create-temp-dir {:prefix "socratic-e2e-data"}))
        d (webkit)
        failed (atom 0)]
    (try
      (println "WebKit (MiniBrowser) at 390x844")
      (doseq [[what ok v] (walk d shots data)]
        (when-not ok (swap! failed inc))
        (println (if ok "  ok  " "  FAIL") what (if ok (if (number? v) (str "(" (Math/round (double v)) " ms)") "") (pr-str v))))
      (catch Exception e
        (swap! failed inc)
        (println "  FAIL stopped:" (pr-str e)))
      (finally ((:close d))))
    (println "screenshots:" shots)
    (System/exit (if (zero? @failed) 0 1))))
