;; The phone's dock: a seeded random walk by touch over every view.
(ns varv.thumb-reach-e2e
  "Every view is one tap from the thumb, and a way back leads where you came
  from. A throwaway controller with a list longer than the screen and
  two sessions; headless Chrome as an iPhone, upright, on its side and small,
  taps its way around at random, by coordinates, so a control that something
  covers fails as it would under a thumb. The oracle is a model of the
  browser's history: a stack of the views tapped through. After every step
  the address must be the model's, and the view must end where the dock
  begins, the dock clear of the home indicator, and each control a tap can
  reach at least 44 px high. A laptop must see no dock, and of all the pages
  opened only the last may still hold a stream to the server. `bb
  test:thumb-reach-e2e` runs it, VARV_E2E_SEED replays a walk, and
  VARV_E2E_SHOTS names where a screenshot of each view goes."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [varv.detail-layout-e2e]
            [varv.hermetic :as hermetic]
            [varv.laptop-e2e]
            [varv.super :as super]
            [varv.web :as web]))

(def ^:private phones
  [{:name "upright" :width 390 :height 844 :insets {:top 47 :bottom 34} :walks 4 :steps 20}
   {:name "sideways" :width 844 :height 390 :insets {:left 47 :right 47 :bottom 21} :walks 2 :steps 20}
   {:name "small" :width 360 :height 640 :insets {} :walks 2 :steps 20}])

(def ^:private titles
  ["Keep the paper look when the phone is in dark mode" "Inbox: dragging to select text does not work"
   "Reboot leaves the voice service off until login" "Show a thread's cost beside its age"
   "jj tab: undo from the operations list" "Move the backups to the new disk"
   "Notifications arrive twice after the laptop sleeps, once from each stream" "Shorter Worker briefs"
   "Term: keep the scroll position when a pane is switched" "Quiet hours" "Trim the skills nobody uses"])

(defn- seed!
  "A list longer than any screen: threads, an ask, two follow-ups, and two
  sessions with something to read. This process stands in for theirs, as a
  session is live while its pid is."
  [c dir opened]
  (let [call #'varv.detail-layout-e2e/call]
    (doseq [t titles] (call dir {:command :thread! :args {:title t}}))
    (call dir {:command :start-worker! :args {:thread "T1" :workflow :investigation :brief "look" :repo (str (fs/home))}})
    (hermetic/wait-for #(seq @opened))
    (let [token (:token (last @opened))
          as (fn [command args] (call dir {:token token :command command :args args}))]
      (doseq [[title sev] [["The clock in the header lags a minute after sleep" :high] ["Rex ignores Alt+W in copy mode" :medium]]]
        (as :file-followup! {:title title :severity sev :why "Seen while checking the paper look at night." :brief "Reproduce and fix."}))
      (as :ask! {:kind :question :stopped true :text "Keep the paper look at night, or darken it?" :recommended "keep"
                 :options [{:id "keep" :label "Keep paper"} {:id "dark" :label "Darken after sunset"}]}))
    (doseq [[id project] [["20261222-100000-000" "varv"] ["20261222-110000-000" "tern"]]
            :let [root (fs/create-dirs (fs/path (:conversations c) id))]]
      (spit (str (fs/path root "agent.json"))
            (json/generate-string {:pid (.pid (java.lang.ProcessHandle/current)) :project (str "/home/me/projects/" project) :busy false}))
      (spit (str (fs/path root "messages.jsonl"))
            (str/join (map #(str (json/generate-string %) "\n")
                           (cons {:role "user" :content (str "Why does " project " keep two streams open?")}
                                 (mapcat (fn [n]
                                           [{:role "assistant" :content "" :tool_calls [{:id (str "t" n) :type "function" :function {:name "clojure" :arguments (json/generate-string {:code (str "(streams " n ")")})}}]}
                                            {:role "tool" :tool_call_id (str "t" n) :content "[:inbox :session]"}
                                            {:role "assistant" :content (str "Stream " n " serves the **Inbox**; the page closes it once `EventSource` reports an error, then opens a new one after a short wait.")}])
                                         (range 6)))))))))

(def ^:private observe
  "What a thumb meets: the address, the dock's box and the view's, and the
  controls shown whole, by height. A link inside prose is not a control."
  "(() => {
     const probe = document.createElement('div');
     probe.style.cssText = 'position:fixed;visibility:hidden;padding-bottom:env(safe-area-inset-bottom)';
     document.body.append(probe);
     const inset = parseFloat(getComputedStyle(probe).paddingBottom); probe.remove();
     const dock = document.querySelector('.dock'), shown = !!dock && dock.getClientRects().length > 0;
     const view = document.querySelector('.frame > :first-child').getBoundingClientRect();
     const hit = (e) => { const r = e.getBoundingClientRect(); const t = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2); return !!t && (e === t || e.contains(t)); };
     const size = (e) => { const r = (e.closest('label') || e).getBoundingClientRect(); return {text: (e.textContent || e.placeholder || e.getAttribute('aria-label') || '').trim().slice(0, 40), h: Math.round(r.height)}; };
     const controls = [...document.querySelectorAll('.frame button, .frame a, .frame input, .frame textarea, .frame select, .frame summary')].filter(e => !e.closest('.message.assistant p, .message.assistant li') && hit(e)).map(size);
     return {hash: location.hash, dock: shown, inset, vh: innerHeight, sideways: document.documentElement.scrollWidth - innerWidth,
             gap: shown ? Math.round(dock.getBoundingClientRect().top - view.bottom) : null,
             tabs: shown ? [...dock.children].map(e => ({...size(e), href: e.getAttribute('href'), hit: hit(e), bottom: Math.round(e.getBoundingClientRect().bottom)})) : [],
             small: controls.filter(c => c.h < 44)};
   })()")

(defn- tap!
  "Touch the middle of the element JS names once it shows, whatever lies there."
  [d js]
  (let [{:keys [x y]} (#'varv.laptop-e2e/wait! d (str "(() => { const r = (" js ").getBoundingClientRect(); return r.width > 0 && {x: r.left + r.width / 2, y: r.top + r.height / 2} })()") 5000)]
    (when-not x (throw (ex-info (str "nothing to tap: " js) {:page ((:eval d) "location.hash + ' ' + document.body.innerText.slice(0, 300)")})))
    ((:send! d) "Input.dispatchTouchEvent" {:type "touchStart" :touchPoints [{:x x :y y}]})
    ((:send! d) "Input.dispatchTouchEvent" {:type "touchEnd" :touchPoints []})))

(defn- labelled [selector label]
  (str "[...document.querySelectorAll('" selector "')].find(e => e.textContent.trim().startsWith('" label "'))"))

(def ^:private views
  "Each view's name in the dock or its sheet, and the address it opens. Term
  is not walked: it has no dock, and it would show the person's live panes."
  {"Inbox" #"#inbox" "Router" #"#router" "Docs" #"#docs" "jj" #"#jj" "Laptop" #"#laptop"})

(def ^:private starts
  "Where the page opens: a notification or a kept tab can open any view, with
  no history behind it."
  ["#inbox" "#T1" "#s/20261222-100000-000" "#router" "#docs" "#jj" "#laptop"])

(def ^:private dock-links
  "The dock's tabs in order, with the address each names; More opens the sheet."
  [["Inbox" "#inbox"] ["Term" "#term"] ["Router" "#router"] ["Docs" "#docs"] ["More" nil]])

(def ^:private in-sheet #{"jj" "Laptop"})

(defn- step
  "The model: the stack of addresses after ACTION, the newest last. Opening
  the view already shown adds nothing, and with nothing behind it the way
  back leads to the Inbox."
  [stack [action target]]
  (case action
    :open (if (re-matches (views target) (peek stack)) stack (conj stack (views target)))
    :thread (conj stack #"#T\d+")
    :back (if (next stack) (pop stack) ["#inbox"])
    :peek stack))

(defn- same? [want hash]
  (if (string? want) (= want hash) (boolean (re-matches want hash))))

(defn- choices
  "What a thumb can do at STACK."
  [stack]
  (cond-> (into [[:peek]] (map (fn [v] [:open v])) (keys views))
    (= "#inbox" (peek stack)) (into [[:thread] [:thread]])
    (not= "#inbox" (peek stack)) (into [[:back] [:back]])))

(defn- act! [d wait! [action target]]
  (case action
    :open (do (when (in-sheet target)
                (tap! d (labelled ".dock-tab" "More"))
                (wait! d "!!document.querySelector('.sheet')" 5000))
              (tap! d (labelled (if (in-sheet target) ".sheet-row" ".dock-tab") target)))
    :thread (tap! d "document.querySelector('.list a.row')")
    :back (tap! d "[...document.querySelectorAll('.back')].find(e => e.getClientRects().length)")
    :peek (do (tap! d (labelled ".dock-tab" "More"))
              (wait! d "!!document.querySelector('.sheet')" 5000)
              (tap! d "document.querySelector('.sheet-scrim')"))))

(defn- faults
  "What is wrong with SEEN after a step that should end at WANT."
  [want {:keys [hash dock inset vh gap tabs small sideways] :or {sideways 0}}]
  (cond-> []
    (not (same? want hash)) (conj [:address (str want) hash])
    (not dock) (conj [:no-dock])
    (not= 0 gap) (conj [:view-and-dock-overlap-or-part gap])
    (not= dock-links (map (juxt :text :href) tabs)) (conj [:wrong-tabs tabs])
    (not (every? :hit tabs)) (conj [:tab-covered tabs])
    (some #(or (< (:h %) 44) (> (:bottom %) (- vh inset))) tabs) (conj [:tab-out-of-reach tabs])
    (pos? sideways) (conj [:runs-off-sideways sideways])
    (seq small) (conj [:small-targets (vec (take 6 small))])))

(defn- weighted
  "One of CS, each as likely as WEIGHT gives its action and target."
  [^java.util.Random rng weight cs]
  (loop [n (.nextInt rng (int (reduce + (map weight cs)))) [c & more] cs]
    (if (< n (weight c)) c (recur (- n (weight c)) more))))

(defn- device! [d {:keys [width height insets touch] :or {touch true}}]
  (let [send! (:send! d)]
    (send! "Emulation.setDeviceMetricsOverride" {:width width :height height :deviceScaleFactor 2 :mobile touch})
    (send! "Emulation.setTouchEmulationEnabled" (cond-> {:enabled touch} touch (assoc :maxTouchPoints 5)))
    (send! "Emulation.setSafeAreaInsetsOverride" {:insets (or insets {})})))

(defn- walk!
  "STEPS random taps on PHONE from START; {:reached :fault}, stopping at the
  first fault. The first tap stays on START, so its view is checked too. Each walk draws its own weights, so some mostly climb back and others pile
  up history."
  [d ^java.util.Random rng url shots {:keys [name steps start] :as phone}]
  (let [wait! #'varv.laptop-e2e/wait!
        weight (memoize (fn [_] (inc (.nextInt rng 6))))
        shows (fn [want] (str "new RegExp(" (json/generate-string (str "^" want "$")) ").test(location.hash) && window.shown === location.hash && !document.querySelector('.sheet')"))]
    (device! d phone)
    ((:go d) "about:blank")
    ((:go d) (str url start))
    (when-not (wait! d "document.querySelector('.dock-tab') !== null")
      (throw (ex-info "the dock never showed" {:phone name :start start})))
    ;; The address changes a frame before the view does. The page's own listener
    ;; came first and paints before this one runs.
    ((:eval d) "(window.shown = location.hash, addEventListener('hashchange', () => { window.shown = location.hash }), true)")
    (loop [n 0 stack [start] reached {} trail []]
      (if (= n steps)
        {:reached reached}
        (let [action (if (zero? n) [:peek] (weighted rng weight (choices stack)))
              stack' (step stack action)
              want (peek stack')]
          (let [missed (try (act! d wait! action) nil (catch clojure.lang.ExceptionInfo e [(ex-message e) (ex-data e)]))
                _ (wait! d (shows want) 5000)
                seen ((:eval d) observe)
                bad (cond->> (faults want seen) missed (into [missed]))
                view (re-find #"^#[A-Za-z]+" (str (:hash seen)))
                trail (conj trail action)]
            (when-not (or (nil? view) (reached view))
              (try ((:shot d) (str (fs/path shots (str name "-" (subs view 1) ".png")))) (catch Exception _ nil)))
            (if (seq bad)
              {:reached reached :fault {:start start :step n :trail trail :faults bad}}
              (recur (inc n) (conj (pop stack') (:hash seen)) (update reached view (fnil inc 0)) trail))))))))

(defn- laptop
  "What a mouse gets: the header's links, and no dock."
  [d url]
  (device! d {:width 1280 :height 800 :touch false})
  ((:go d) "about:blank")
  ((:go d) url)
  (#'varv.laptop-e2e/wait! d "document.querySelectorAll('.list a.row').length > 5 && document.querySelector('.lh .link[href=\"#router\"]') !== null")
  ((:eval d) "({dock: document.querySelector('.dock').getClientRects().length > 0, links: [...document.querySelectorAll('.lh .link')].filter(e => e.getClientRects().length).map(e => e.textContent)})"))

(defn- tour [d seed shots]
  (let [tmp #(str (fs/create-temp-dir {:prefix (str "varv-thumb-" %)}))
        dir (tmp "super") conversations (tmp "conv") ws (tmp "ws")
        opened (atom [])
        c (super/start! {:dir dir :conversations conversations :scan-ms 10
                         :launch {:workspace! (fn [_ w] (str (fs/create-dirs (fs/path ws (str (:thread w) "-" (:generation w))))))
                                  :open! (fn [spec] (swap! opened conj spec) (str "buf-" (:conversation spec)))
                                  :land! (fn [_] {:landed nil}) :retire! (constantly nil) :release! (constantly nil)}})
        port (+ 20000 (rand-int 20000))
        stop (#'varv.detail-layout-e2e/serve! port conversations dir)
        url (str "http://127.0.0.1:" port "/")
        rng (java.util.Random. seed)]
    (try
      (seed! c dir opened)
      ;; Dealt, not drawn, so every start opens at least one walk.
      (let [deal (cycle (let [l (java.util.ArrayList. ^java.util.Collection starts)] (java.util.Collections/shuffle l rng) (vec l)))
            walks (vec (for [[phone start] (map vector (mapcat #(repeat (:walks %) %) phones) deal)]
                         (assoc (walk! d rng url shots (assoc phone :start start)) :name (str (:name phone) " from " start))))
            reached (apply merge-with + (map :reached walks))
            {:keys [dock links]} (laptop d url)
            streams #(count (get @@#'web/streams dir))]
        (hermetic/wait-for #(= 1 (streams)))
        (concat (for [{:keys [name fault]} walks]
                  [(str name ": every tap leads where it says, and the view ends at a dock in reach") (nil? fault) fault])
                [["the walks reached every view" (= #{"#inbox" "#T" "#s" "#router" "#docs" "#jj" "#laptop"} (set (keys reached))) reached]
                 ["a page left behind holds no stream" (= 1 (streams)) (streams)]
                 ["a laptop has no dock" (false? dock) dock]
                 ["and keeps its links" (= ["Term" "Router" "Docs" "jj" "Laptop"] links) links]]))
      (finally (stop) (super/stop! c)))))

(defn -main [& _]
  (hermetic/fixture
   (fn []
     (let [shots (or (System/getenv "VARV_E2E_SHOTS") (str (fs/create-temp-dir {:prefix "varv-thumb-reach-e2e"})))
           seed (or (some-> (System/getenv "VARV_E2E_SEED") parse-long) (System/currentTimeMillis))
           d (#'varv.laptop-e2e/chrome)
           failed (atom 0)]
       (fs/create-dirs shots)
       (println "seed" seed)
       (try
         (doseq [[what ok v] (tour d seed shots)]
           (when-not ok (swap! failed inc))
           (println (if ok "  ok  " "  FAIL") what (if ok "" (pr-str v))))
         (println "screenshots in" shots)
         (finally ((:close d))))
       (System/exit (if (zero? @failed) 0 1))))))
