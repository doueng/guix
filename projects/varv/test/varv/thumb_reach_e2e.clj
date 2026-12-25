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
  reach at least 44 px high. The Inbox's filters sit under its header,
  however far the list is scrolled. Its round button opens the message to
  the Router: the model also keeps the draft, which outlives closing the
  sheet, moving to another view and a send that fails, and what was sent,
  which must be what the controller delivers. A laptop must see no dock, and
  of all the pages opened only the last may still hold a stream to the
  server. `bb
  test:thumb-reach-e2e` runs it, VARV_E2E_SEED replays a walk, and
  VARV_E2E_SHOTS names where a screenshot of each view goes."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [varv.detail-layout-e2e]
            [varv.hermetic :as hermetic]
            [varv.inbox :as inbox]
            [varv.kaj :as kaj]
            [varv.laptop-e2e]
            [varv.super :as super]
            [varv.web :as web]))

(def ^:private phones
  [{:name "upright" :width 390 :height 844 :insets {:top 47 :bottom 34} :walks 4 :steps 30}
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
     const inset = parseFloat(getComputedStyle(probe).paddingBottom);
     probe.style.paddingRight = 'env(safe-area-inset-right)';
     const right = parseFloat(getComputedStyle(probe).paddingRight); probe.remove();
     const box = (e) => { const r = e && e.getBoundingClientRect(); return r && r.width > 0 ? {w: r.width, h: r.height, top: r.top, bottom: r.bottom, left: r.left, right: r.right, hit: hit(e)} : null; };
     const dock = document.querySelector('.dock'), shown = !!dock && dock.getClientRects().length > 0;
     const view = document.querySelector('.frame > :first-child').getBoundingClientRect();
     const hit = (e) => { const r = e.getBoundingClientRect(); const t = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2); return !!t && (e === t || e.contains(t)); };
     const size = (e) => { const r = (e.closest('label') || e).getBoundingClientRect(); return {text: (e.textContent || e.placeholder || e.getAttribute('aria-label') || '').trim().slice(0, 40), h: Math.round(r.height)}; };
     const controls = [...document.querySelectorAll('.frame button, .frame a, .frame input, .frame textarea, .frame select, .frame summary')].filter(e => !e.closest('.message.assistant p, .message.assistant li') && hit(e)).map(size);
     return {hash: location.hash, dock: shown, inset, vh: innerHeight, sideways: document.documentElement.scrollWidth - innerWidth,
             gap: shown ? Math.round(dock.getBoundingClientRect().top - view.bottom) : null,
             tabs: shown ? [...dock.children].map(e => ({...size(e), href: e.getAttribute('href'), hit: hit(e), bottom: Math.round(e.getBoundingClientRect().bottom)})) : [],
             small: controls.filter(c => c.h < 44),
             tell: box(document.querySelector('.tell')), head: box(document.querySelector('.lh')), scrolled: document.querySelector('.list')?.scrollTop ?? 0, chips: box(document.querySelector('.chips')),
             list: box(document.querySelector('.list')), edge: innerWidth - right, field: !!box(document.querySelector('.list .say'))};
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
  "Each view's name in the dock or its sheet, and the address it opens."
  {"Inbox" #"#inbox" "Term" #"#term" "Router" #"#router" "Utkik" #"#utkik" "Docs" #"#docs" "jj" #"#jj" "Heavy" #"#heavy" "Laptop" #"#laptop"})

(def ^:private starts
  "Where the page opens: a notification or a kept tab can open any view, with
  no history behind it."
  ["#inbox" "#T1" "#s/20261222-100000-000" "#router" "#utkik" "#docs" "#jj" "#heavy" "#laptop" "#term"])

(def ^:private dock-links
  "The dock's tabs in order, with the address each names; More opens the sheet."
  [["Inbox" "#inbox"] ["Term" "#term"] ["Router" "#router"] ["Utkik" "#utkik"] ["Docs" "#docs"] ["More" nil]])

(def ^:private in-sheet #{"jj" "Heavy" "Laptop"})

(defn- step
  "The model: the stack of addresses after ACTION, the newest last. Opening
  the view already shown adds nothing, and with nothing behind it the way
  back leads to the Inbox."
  [stack [action target]]
  (case action
    :open (if (re-matches (views target) (peek stack)) stack (conj stack (views target)))
    :thread (conj stack #"#T\d+")
    :back (if (next stack) (pop stack) ["#inbox"])
    (:peek :tell :scroll) stack))

(defn- same? [want hash]
  (if (string? want) (= want hash) (boolean (re-matches want hash))))

(def ^:private roots
  "The two inboxes: the dock leads out of them, so they have no way back."
  #{"#inbox" "#utkik"})

(defn- choices
  "What a thumb can do at STACK. A message to the Router is sent, dropped by
  a tap beside its sheet, or lost on the way. The Inbox and its messages come
  up more often than the rest, or few walks would find a draft to go on with."
  [stack]
  (cond-> (into [[:peek] [:open "Inbox"] [:open "Inbox"]] (map (fn [v] [:open v])) (keys views))
    (= "#inbox" (peek stack)) (into (into [[:thread] [:thread] [:scroll 1] [:scroll 60] [:scroll 9999] [:scroll -9999]] (mapcat #(repeat 8 [:tell %])) [:send :drop :lose]))
    (not (roots (str (peek stack)))) (into [[:back] [:back]])))

(def ^:private texts
  "What the person writes: to the Router, to a thread by its handle, nothing
  but spaces, and what a careless encoder breaks."
  ["Keep the paper look" "T1 keep the paper look" "Quiet hours, please" "T1, darken it" "  " "" "\"quotes\" & <b>" "smörgås 🧭 e\u0301"])

(defn- write
  "The model of ACTION on a page holding DRAFT: {:draft :sent :told}, :sent
  the message that leaves, if one does, and :told how the message ended and
  what it started from."
  [draft [action end text]]
  (let [written (str draft text)
        from (if (= "" draft) :new :drafted)]
    (cond (not= :tell action) {:draft draft}
          (str/blank? written) {:draft written :told [from :blank]}
          (= :send end) {:draft "" :sent (str/trim written) :told [from :send]}
          :else {:draft written :told [from end]})))

(defn- tell!
  "Open the message to the Router over DRAFT, add TEXT, and END it."
  [d wait! draft [_ end text]]
  (let [field "document.querySelector('.sheet .say input')"
        holds (fn [s] (str "document.activeElement === " field " && " field ".value === " (json/generate-string s)))
        need! (fn [what js] (when-not (wait! d js 5000) (throw (ex-info what {:field ((:eval d) (str field "?.value"))}))))
        block! (fn [urls] ((:send! d) "Network.setBlockedURLs" {:urls urls}))
        written (str draft text)
        drop! #(tap! d "document.querySelector('.sheet-scrim')")]
    (tap! d "document.querySelector('.tell')")
    (need! "the button opens the field, focused, on the kept draft" (holds draft))
    ((:send! d) "Input.insertText" {:text text})
    (need! "the field takes the text" (holds written))
    ((:snap d) "tell")
    (case end
      :drop (drop!)
      :send (do (tap! d "document.querySelector('.sheet .send')")
                (when (str/blank? written) (drop!)))
      :lose (if (str/blank? written)
              (drop!)
              (try (block! ["*/api/super/say"])
                   (tap! d "document.querySelector('.sheet .send')")
                   (need! "a failed send says so and keeps the text" (str "!!document.querySelector('.sheet .conflict') && " field ".value === " (json/generate-string written)))
                   (drop!)
                   (finally (block! [])))))))

(defn- act! [d wait! draft [action target :as step]]
  (case action
    :tell (tell! d wait! draft step)
    :open (do (when (in-sheet target)
                (tap! d (labelled ".dock-tab" "More"))
                (wait! d "!!document.querySelector('.sheet')" 5000))
              (tap! d (labelled (if (in-sheet target) ".sheet-row" ".dock-tab") target)))
    :scroll ((:eval d) (str "document.querySelector('.list').scrollBy(0, " target ")"))
    :thread (tap! d "[...document.querySelectorAll('.list a.row')].find(e => { const r = e.getBoundingClientRect(); return e.contains(document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2)) })")
    :back (tap! d "[...document.querySelectorAll('.back')].find(e => e.getClientRects().length)")
    :peek (do (tap! d (labelled ".dock-tab" "More"))
              (wait! d "!!document.querySelector('.sheet')" 5000)
              (tap! d "document.querySelector('.sheet-scrim')"))))

(defn- tell-faults
  "What is wrong with the Inbox's round button: it floats whole at the list's
  right edge, just over the list's foot, and no message field takes the
  list's room."
  [{:keys [tell list edge field]}]
  (let [{:keys [w h bottom right hit]} tell
        over (when tell (- (:bottom list) bottom))]
    (cond-> []
      (not (and hit (= w h) (<= 44 w 64))) (conj [:no-round-button tell])
      (and tell (not (<= 0 (- (min edge (:right list)) right) 24))) (conj [:button-off-the-edge tell])
      (and over (not (<= 4 over 24))) (conj [:button-not-over-the-foot over])
      field (conj [:field-in-the-list]))))

(defn- filter-faults
  "What is wrong with the Inbox's filters: they sit whole under the header,
  which is at the top. On its side a phone lets them scroll away."
  [{:keys [head chips list scrolled vh]}]
  (when (or (> vh 480) (zero? scrolled))
    (cond-> []
      (not (and head (< -1 (- (:top head) (:top list)) 1))) (conj [:header-not-at-the-top head])
      (not (and (:hit chips) (< -1 (- (:top chips) (:bottom head)) 1))) (conj [:filters-not-under-the-header chips head scrolled]))))

(defn- faults
  "What is wrong with SEEN after a step that should end at WANT."
  [want {:keys [hash dock inset vh gap tabs small sideways] :or {sideways 0} :as seen}]
  (cond-> []
    (not (same? want hash)) (conj [:address (str want) hash])
    (not dock) (conj [:no-dock])
    (not= 0 gap) (conj [:view-and-dock-overlap-or-part gap])
    (not= dock-links (map (juxt :text :href) tabs)) (conj [:wrong-tabs tabs])
    (not (every? :hit tabs)) (conj [:tab-covered tabs])
    (some #(or (< (:h %) 44) (> (:bottom %) (- vh inset))) tabs) (conj [:tab-out-of-reach tabs])
    (pos? sideways) (conj [:runs-off-sideways sideways])
    (seq small) (conj [:small-targets (vec (take 6 small))])
    (= "#inbox" hash) (into (concat (tell-faults seen) (filter-faults seen)))))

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
  "STEPS random taps on PHONE from START; {:reached :told :sent :fault},
  stopping at the first fault. The first tap stays on START, so its view is
  checked too. Each walk draws its own weights, so some mostly climb back and others pile
  up history."
  [d ^java.util.Random rng url shots {:keys [name steps start] :as phone}]
  (let [wait! #'varv.laptop-e2e/wait!
        snap #(try ((:shot d) (str (fs/path shots (str name "-" % ".png")))) (catch Exception _ nil))
        d (assoc d :snap snap)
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
    (loop [n 0 stack [start] draft "" out {:reached {} :told {} :sent []} trail []]
      (if (= n steps)
        out
        (let [choice (if (zero? n) [:peek] (weighted rng weight (choices stack)))
              action (cond-> choice (= :tell (first choice)) (conj (texts (.nextInt rng (count texts)))))
              {draft' :draft :keys [sent told]} (write draft action)
              stack' (step stack action)
              want (peek stack')]
          (let [missed (try (act! d wait! draft action) nil (catch clojure.lang.ExceptionInfo e [(ex-message e) (ex-data e)]))
                _ (wait! d (shows want) 5000)
                seen ((:eval d) observe)
                bad (cond->> (faults want seen) missed (into [missed]))
                view (re-find #"^#[A-Za-z]+" (str (:hash seen)))
                trail (conj trail action)]
            (when-not (or (nil? view) (get-in out [:reached view]))
              (snap (subs view 1)))
            (if (seq bad)
              (assoc out :fault {:start start :step n :trail trail :faults bad})
              (recur (inc n) (conj (pop stack') (:hash seen)) draft'
                     (cond-> (update-in out [:reached view] (fnil inc 0))
                       (and (= "#inbox" view) (> (:vh seen) 480) (> (:scrolled seen) 44)) (update :scrolled (fnil inc 0))
                       told (update-in [:told told] (fnil inc 0))
                       sent (update :sent conj sent))
                     trail))))))))

(defn- delivered
  "The phone's messages in every mailbox under CONVERSATIONS, as
  [conversation text], the text without the mail's header."
  [conversations]
  (for [root (fs/list-dir conversations) {:keys [text]} (inbox/pending root)
        :let [[_ said] (re-find #"(?s)\[(?:T\d+ from )?phone\] (.*)" text)] :when said]
    [(fs/file-name root) said]))

(defn- addressed
  "Where TEXT should go: a leading T1 names its Worker, the rest is the Router's."
  [text]
  (if-let [[_ said] (re-matches #"(?s)T1,? (.*)" text)] ["super-W1" said] ["router" text]))

(defn- laptop
  "What a mouse gets: the header's links, and no dock."
  [d url]
  (device! d {:width 1280 :height 800 :touch false})
  ((:go d) "about:blank")
  ((:go d) url)
  (#'varv.laptop-e2e/wait! d "document.querySelectorAll('.list a.row').length > 5 && document.querySelector('.lh .link[href=\"#router\"]') !== null")
  ((:eval d) "({dock: document.querySelector('.dock').getClientRects().length > 0, tell: document.querySelector('.tell').getClientRects().length > 0, field: document.querySelector('.list .say input').getClientRects().length > 0, links: [...document.querySelectorAll('.lh .link')].filter(e => e.getClientRects().length).map(e => e.textContent)})"))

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
    ;; A kaj that is not there, so Term never shows the person's live panes.
    (alter-var-root #'kaj/socket-path (constantly (constantly (str (fs/path dir "no-kaj.sock")))))
    (try
      (seed! c dir opened)
      (#'varv.detail-layout-e2e/call dir {:command :register-router! :args {:conversation "router"}})
      ((:send! d) "Network.enable" {})
      ;; A tap focuses the field only in a page that has the focus itself.
      ((:send! d) "Emulation.setFocusEmulationEnabled" {:enabled true})
      ;; Dealt, not drawn, so every start opens at least one walk.
      (let [deal (cycle (let [l (java.util.ArrayList. ^java.util.Collection starts)] (java.util.Collections/shuffle l rng) (vec l)))
            walks (vec (for [[phone start] (map vector (mapcat #(repeat (:walks %) %) phones) deal)]
                         (assoc (walk! d rng url shots (assoc phone :start start)) :name (str (:name phone) " from " start))))
            reached (apply merge-with + (map :reached walks))
            told (apply merge-with + (map :told walks))
            sent (frequencies (map addressed (mapcat :sent walks)))
            _ (hermetic/wait-for #(= sent (frequencies (delivered conversations))))
            {:keys [dock links tell field]} (laptop d url)
            streams #(count (get @@#'web/streams dir))]
        (hermetic/wait-for #(= 1 (streams)))
        (concat (for [{:keys [name fault]} walks]
                  [(str name ": every tap leads where it says, and the view ends at a dock in reach") (nil? fault) fault])
                [["the walks reached every view" (= #{"#inbox" "#T" "#s" "#router" "#utkik" "#docs" "#jj" "#heavy" "#laptop" "#term"} (set (keys reached))) reached]
                 ["the walks met the filters over a scrolled list" (some :scrolled walks) (mapv :scrolled walks)]
                 [(str "the walks sent, dropped and lost messages, new and drafted: " (pr-str told))
                  (every? told (for [from [:new :drafted] end [:send :drop :lose]] [from end])) told]
                 ["what was sent, and nothing else, reached whom it names once" (= sent (frequencies (delivered conversations)))
                  {:sent sent :delivered (delivered conversations)}]
                 ["a page left behind holds no stream" (= 1 (streams)) (streams)]
                 ["a laptop has no dock" (false? dock) dock]
                 ["nor the round button, but the field in the list" (= [false true] [tell field]) [tell field]]
                 ["and keeps its links" (= ["Term" "Router" "Utkik" "Docs" "jj" "Heavy" "Laptop"] links) links]]))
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
