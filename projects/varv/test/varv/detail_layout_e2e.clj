;; The thread page, at a phone's widths and a laptop's, over a thread whose
;; every field holds content that breaks layouts.
(ns varv.detail-layout-e2e
  "The thread page holds whatever a Worker writes: unbroken words, long URLs
  and paths, code with long lines, wide tables. A throwaway controller gets a
  thread with all of it in its title, ask, options, details, follow-ups,
  progress and last message; headless Chrome opens it on each device in the
  menu below, light and dark, and checks what a reader sees: nothing runs
  off the page or past its box, nothing is clipped, every control is big
  enough for a thumb on a touch screen, the faces the page asks for exist in
  the weights and styles it asks for, and numbers that line up in columns
  are tabular. `bb test:detail-layout-e2e` runs it; VARV_E2E_SHOTS names
  where its screenshots go: per device and scheme, the first screenful and
  the whole page."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [varv.hermetic :as hermetic]
            [varv.laptop-e2e]
            [varv.super :as super]
            [varv.super.client :as client]
            [varv.web :as web]
            [clojure.string :as str]
            [org.httpkit.server :as server]))

(def ^:private login "owner@example.com")

(def ^:private devices
  "Phones at the narrow, common and wide ends of what people carry, a
  laptop, and a laptop's window as narrow as a phone; touch picks the look."
  [{:name "phone-360" :width 360 :height 780 :scale 3 :touch true}
   {:name "phone-390" :width 390 :height 844 :scale 3 :touch true}
   {:name "phone-430" :width 430 :height 932 :scale 3 :touch true}
   {:name "iphone-notch" :width 390 :height 844 :scale 3 :touch true :insets {:top 47 :bottom 34}}
   {:name "iphone-landscape" :width 844 :height 390 :scale 3 :touch true :insets {:left 47 :right 47 :bottom 21}}
   {:name "laptop-1280" :width 1280 :height 800 :scale 1 :touch false}
   {:name "window-390" :width 390 :height 844 :scale 1 :touch false}])

(def ^:private url
  "https://example.com/varv/threads/T659/evidence/verify.html?width=360&device=iphone&theme=paper&note=a-query-string-that-never-ends-and-has-no-spaces-at-all")

(def ^:private path
  "/home/engstrand/.local/state/varv/workflows/20261220-190612-607-change/evidence/detail-layout/phone-360-light.png")

(def ^:private word
  "Donaudampfschifffahrtselektrizitätenhauptbetriebswerkbauunterbeamtengesellschaft")

(def ^:private final-text
  (str "## What changed\n\n"
       "The page now wraps " word " and " url " and paths such as " path " whole. W896 did it for T659.\n\n"
       "- a list item that carries `a-long-inline-code-span-with-no-spaces-in-it-at-all-anywhere()` and runs on\n"
       "- 1,234,567 tokens · 89.0% · 00:12:34\n\n"
       "| check | 360 px | 390 px | 430 px | 1280 px | result | evidence | note |\n"
       "|---|---|---|---|---|---|---|---|\n"
       "| overflow | 0 | 0 | 0 | 0 | pass | `" path "` | none |\n"
       "| clipped | 0 | 0 | 0 | 0 | pass | " url " | none |\n\n"
       "```clojure\n(defn overflow? [el] (> (.-scrollWidth el) (.-clientWidth el))) ;; a comment that runs far past the right edge of any phone screen\n```\n\n"
       "> A quote with " word " in it.\n\nDone."))

(defn- serve! [port conversations dir]
  (let [h (web/handler conversations (constantly login) dir (constantly {}) (constantly {}) (str (fs/path dir "no-utkik")))]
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
  "T1 with a long-winded Worker: a stopped ask, an action ask, follow-ups,
  notes and milestones, and a last message, each with content that breaks
  layouts."
  [c dir opened]
  (call dir {:command :thread! :args {:title (str "Phone detail page: " word " at " url)}})
  (let [w (:id (call dir {:command :start-worker! :args {:thread "T1" :workflow :investigation :brief "look" :repo (str (fs/home))}}))
        _ (hermetic/wait-for #(seq @opened))
        {:keys [token conversation]} (last @opened)
        as (fn [command args] (call dir {:token token :command command :args args}))]
    (hermetic/wait-for #(seq (fs/glob (fs/path (:conversations c) (str "super-" w) "mailbox") "*.json")))
    (as :note! {:text (str "Rendered at 360, 390 and 430 px; see " path)})
    (as :milestone! {:text (str "Overflow found in " word)})
    (as :note! {:text url})
    (doseq [[title sev] [[(str "Rex ignores " word " in copy mode") :high]
                         [(str "Tern wraps " (subs url 0 140)) :medium]]]
      (as :file-followup! {:title title :severity sev :why (str "Seen while rendering " path) :brief (str "Fix " word) :evidence path}))
    (as :ask! {:kind :action :text (str "Restart the hub at " (subs url 0 120) "?") :options [{:id "yes" :label "Yes"} {:id "no" :label "No"}]})
    (as :ask! {:kind :question :stopped true :recommended "keep"
               :text (str "Keep the paper look in dark mode, or switch to " word "?")
               :details (str "Context: " url "\n\n(defn a-very-long-function-name-that-never-wraps [x] (inc x))")
               :evidence path
               :options [{:id "keep" :label (str "Keep paper, " word)}
                         {:id "night" :label (str "FT night at " path)}
                         {:id "ask" :label "Ask me later"}]})
    (spit (str (fs/path (:conversations c) conversation "messages.jsonl"))
          (str (json/generate-string {:role "assistant" :content final-text}) "\n"))
    w))

(defn- clip-detail
  "V printed, cut to a screenful so a failing run stays readable; report.json
  keeps all of it."
  [v]
  (let [s (pr-str v)] (if (> (count s) 600) (str (subs s 0 600) " …") s)))

(def ^:private observe
  "The page-side half of the oracle, test/varv/detail_layout.js."
  (let [file (str (fs/path (fs/parent *file*) "detail_layout.js"))] (delay (slurp file))))

(def ^:private schemes
  "Light as it comes, and dark with reduced motion asked for, as a phone set
  to both at night would."
  [{:scheme "light" :reduce false} {:scheme "dark" :reduce true}])

(defn- open!
  "DEVICE in SCHEME at thread T1, every fold open; the page's measurements."
  [d port {:keys [width height scale touch insets]} {:keys [scheme reduce]}]
  (let [{:keys [send! go]} d]
    (send! "Emulation.setDeviceMetricsOverride" {:width width :height height :deviceScaleFactor scale :mobile touch})
    (send! "Emulation.setTouchEmulationEnabled" (cond-> {:enabled touch} touch (assoc :maxTouchPoints 5)))
    (send! "Emulation.setEmulatedMedia" {:features [{:name "prefers-color-scheme" :value scheme}
                                                    {:name "prefers-reduced-motion" :value (if reduce "reduce" "no-preference")}]})
    (send! "Emulation.setSafeAreaInsetsOverride" {:insets (or insets {})})
    (go (str "http://127.0.0.1:" port "/#T1"))
    (#'varv.laptop-e2e/wait! d "document.readyState === 'complete' && document.querySelectorAll('.detail .ask').length === 2 && document.querySelectorAll('.detail .fu').length === 2 && !!document.querySelector('.detail .final')")
    ((:eval d) "document.fonts.ready.then(() => (document.querySelectorAll('.detail details').forEach(e => e.open = true), true))")
    ((:eval d) @observe)))

(defn- drawn-by
  "FACE (family|weight|style, as the page tagged it) and the fonts that drew
  its element: the oracle for synthetic bold and italic."
  [{:keys [send!]}]
  (let [root (get-in (send! "DOM.getDocument" {:depth 0}) [:root :nodeId])]
    (for [node (:nodeIds (send! "DOM.querySelectorAll" {:nodeId root :selector "[data-face]"}))
          :let [attrs (apply hash-map (:attributes (send! "DOM.getAttributes" {:nodeId node})))]]
      [(get attrs "data-face") (:fonts (send! "CSS.getPlatformFontsForNode" {:nodeId node}))])))

(defn- synthetic
  "Faces drawn with a font that lacks the weight or slant asked for, which
  the browser then fakes by smearing or slanting the glyphs."
  [drawn]
  (for [[face fonts] drawn
        :let [[_ weight style] (str/split face #"\|")
              names (map #(str (:familyName %) " " (:postScriptName %)) fonts)
              bold? (>= (parse-long weight) 600)
              italic? (not= "normal" style)]
        :when (or (and bold? (not-any? #(re-find #"(?i)bold|semi|demi|heavy|black" %) names))
                  (and italic? (not-any? #(re-find #"(?i)italic|oblique" %) names)))]
    {:face face :drawn-by names}))

(defn- served
  "Faces of a family the site serves that something else drew."
  [drawn]
  (for [[face fonts] drawn
        :when (str/starts-with? face "JetBrains Mono|")
        :when (not-every? #(str/starts-with? (:familyName %) "JetBrains Mono") fonts)]
    {:face face :drawn-by (map :familyName fonts)}))

(defn- whole-page!
  "A screenshot of the whole thread page, every fold open, at FILE."
  [d {:keys [width height scale touch]} file]
  (let [h ((:eval d) "document.querySelector('section.detail').scrollHeight")]
    ((:send! d) "Emulation.setDeviceMetricsOverride" {:width width :height (max height h) :deviceScaleFactor (min 2 scale) :mobile touch})
    (#'varv.laptop-e2e/wait! d "new Promise(r => requestAnimationFrame(() => requestAnimationFrame(() => r(true))))")
    (try ((:shot d) file) (catch Exception _ nil))
    ((:send! d) "Emulation.setDeviceMetricsOverride" {:width width :height height :deviceScaleFactor scale :mobile touch})))

(defn- checks
  "[what passed? detail] for one device and scheme."
  [{:keys [touch]} {:keys [reduce]} seen drawn]
  (let [{:keys [insets safe]} seen
        small (remove #(and (>= (:w %) 44) (>= (:h %) 44)) (:targets seen))]
    (cond-> [["nothing runs off the page sideways" (and (<= (:pageOverflow seen) 0) (<= (:paneOverflow seen) 0)) (select-keys seen [:pageOverflow :paneOverflow])]
             ["no text runs past its box or the safe area" (empty? (:escapes seen)) (:escapes seen)]
             ["no box cuts its content off" (empty? (:clipped seen)) (:clipped seen)]
             ["all text meets WCAG contrast" (empty? (:contrast seen)) (:contrast seen)]
             ["time and id columns use tabular figures" (empty? (:columns seen)) (:columns seen)]
             ["no synthetic bold or italic" (empty? (synthetic drawn)) (synthetic drawn)]
             ["the served mono face draws its own text" (empty? (served drawn)) (served drawn)]
             ["prose keeps a readable measure (at most 90 characters a line)" (empty? (:measure seen)) (:measure seen)]
             ["the header clears the top safe area and the end clears the bottom"
              (and (>= (:top safe) (:top insets)) (<= (:bottom safe) (- (:vh safe) (:bottom insets)))) (assoc safe :insets insets)]]
      touch (conj ["every control is at least 44 px square" (empty? small) small])
      reduce (conj ["nothing moves with reduced motion asked for" (empty? (:motion seen)) (:motion seen)]))))

(defn- walk [d shots]
  (let [dir (str (fs/create-temp-dir {:prefix "varv-detail-layout"}))
        conversations (str (fs/create-temp-dir {:prefix "varv-detail-layout-conv"}))
        ws (str (fs/create-temp-dir {:prefix "varv-detail-layout-ws"}))
        opened (atom [])
        c (super/start! {:dir dir :conversations conversations :scan-ms 10
                         :launch {:workspace! (fn [_ w] (str (fs/create-dirs (fs/path ws (str (:thread w) "-" (:generation w))))))
                                  :open! (fn [spec] (swap! opened conj spec) (str "buf-" (:conversation spec)))
                                  :land! (fn [_] {:landed nil}) :retire! (constantly nil) :release! (constantly nil)}})
        port (+ 20000 (rand-int 20000))
        stop (serve! port conversations dir)]
    (try
      (seed! c dir opened)
      ((:send! d) "DOM.enable" {})
      ((:send! d) "CSS.enable" {})
      (vec (for [device devices
                 scheme schemes
                 :let [run (str (:name device) "-" (:scheme scheme))
                       seen (open! d port device scheme)
                       drawn (drawn-by d)]]
             (do (try ((:shot d) (str (fs/path shots (str run "-screen.png")))) (catch Exception _ nil))
                 (whole-page! d device (str (fs/path shots (str run ".png"))))
                 {:run run :seen (assoc seen :drawn drawn) :checks (checks device scheme seen drawn)})))
      (finally (stop) (super/stop! c)))))

(defn -main [& _]
  (hermetic/fixture
   (fn []
     (let [shots (or (System/getenv "VARV_E2E_SHOTS") (str (fs/create-temp-dir {:prefix "varv-detail-layout-e2e"})))
           d (#'varv.laptop-e2e/chrome)
           failed (atom 0)]
       (fs/create-dirs shots)
       (try
         (let [runs (walk d shots)]
           (spit (str (fs/path shots "report.json")) (json/generate-string runs {:pretty true}))
           (doseq [{:keys [run checks]} runs
                   [what ok v] checks]
             (when-not ok (swap! failed inc))
             (println (if ok "  ok  " "  FAIL") run what (if ok "" (clip-detail v)))))
         (println "screenshots and report.json in" shots)
         (catch Exception e
           (swap! failed inc)
           (println "  FAIL stopped:" (pr-str e)))
         (finally ((:close d))))
       (System/exit (if (zero? @failed) 0 1))))))
