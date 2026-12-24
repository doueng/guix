;; The phone's paper look (T630) and the desktop's dark one (T608) in headless
;; Chrome, one device after another.
(ns varv.phone-look-e2e
  "Which look a device gets (T630): a touch screen gets the Financial Times'
  paper (salmon #fff1e5, Georgia headlines, a matching browser bar and code
  colours that read on paper); a mouse and keyboard get the desktop's dark
  look, whatever the window's width. Each device in the menu below opens the
  page afresh in headless Chrome; the oracle is the device's pointer, never
  its width, and every device must see exactly one stylesheet and code it can
  read. `bb test:phone-look-e2e` runs it; VARV_E2E_SHOTS names where its
  screenshots go."
  (:require [babashka.fs :as fs]
            [varv.laptop-e2e]
            [clojure.string :as str]))

(def ^:private devices
  "The menu, not a range: touch and no touch at a phone's width and at a
  laptop's, so width and pointer disagree in two of the four."
  [{:name "iphone" :width 390 :height 844 :scale 3 :touch true}
   {:name "tablet" :width 1024 :height 1366 :scale 2 :touch true}
   {:name "laptop" :width 1280 :height 800 :scale 1 :touch false}
   {:name "narrow-window" :width 390 :height 844 :scale 1 :touch false}])

(def ^:private looks
  {:paper {:bg "rgb(255, 241, 229)" :font "Georgia" :bar "#fff1e5"}
   :dark {:bg "rgb(30, 30, 46)" :font "\"JetBrains Mono\"" :bar "#1e1e2e"}})

(def ^:private observe
  "What the page shows: its background, the headline's face, the browser bar
  colour in effect, how many stylesheets apply, and the lowest contrast of a
  highlighted Clojure token against a code block's background."
  "(async () => {
     const lum = (c) => { const m = c.match(/\\d+(\\.\\d+)?/g).slice(0, 3).map(Number).map(v => v / 255).map(v => v <= 0.03928 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4); return 0.2126 * m[0] + 0.7152 * m[1] + 0.0722 * m[2]; };
     const rgb = (hex) => { const e = document.createElement('i'); e.style.color = hex; document.body.append(e); const c = getComputedStyle(e).color; e.remove(); return c; };
     const pre = document.createElement('pre'); document.body.append(pre);
     const codeBg = getComputedStyle(pre).backgroundColor; pre.remove();
     const tokens = (window.highlightCode('(defn greet \"Hi\" [name] ;; a comment\\n  (str :hello 42 name))', 'clojure') || []).flat().filter(t => t.color && t.content.trim());
     const contrast = Math.min(...tokens.map(t => { const [a, b] = [lum(rgb(t.color)), lum(codeBg)].sort((x, y) => y - x); return (a + 0.05) / (b + 0.05); }));
     const bar = [...document.querySelectorAll('meta[name=theme-color]')].find(m => !m.media || matchMedia(m.media).matches);
     return {bg: getComputedStyle(document.documentElement).backgroundColor,
             font: getComputedStyle(document.querySelector('.lh h1')).fontFamily.split(',')[0].trim(),
             bar: bar && bar.content,
             sheets: [...document.styleSheets].filter(s => s.href && matchMedia(s.media.mediaText || 'all').matches).map(s => new URL(s.href).pathname),
             tokens: tokens.length, contrast: Math.round(contrast * 100) / 100};
   })()")

(defn- visit
  "DEVICE's view of the page at URL."
  [d url {:keys [width height scale touch]}]
  ((:send! d) "Emulation.setDeviceMetricsOverride" {:width width :height height :deviceScaleFactor scale :mobile touch})
  ((:send! d) "Emulation.setTouchEmulationEnabled" (cond-> {:enabled touch} touch (assoc :maxTouchPoints 5)))
  ((:go d) url)
  (#'varv.laptop-e2e/wait! d "document.readyState === 'complete' && !!window.highlightCode && !!document.querySelector('.lh h1')")
  ((:eval d) observe))

(defn- walk [d shots]
  (let [port (+ 20000 (rand-int 20000))
        stop (#'varv.laptop-e2e/serve! port)
        url (str "http://127.0.0.1:" port "/")
        results (atom [])
        check! (fn [what v] (swap! results conj [what (boolean v) v]) v)]
    (try
      (doseq [{:keys [name touch] :as device} devices
              :let [look (if touch :paper :dark)
                    want (looks look)
                    seen (visit d url device)]]
        (try ((:shot d) (str (fs/path shots (str name ".png")))) (catch Exception _ nil))
        (check! (str name ": the " (clojure.core/name look) " background") (when (= (:bg want) (:bg seen)) seen))
        (check! (str name ": headlines in " (:font want)) (when (= (:font want) (:font seen)) seen))
        (check! (str name ": the browser bar matches the page") (when (= (:bar want) (:bar seen)) seen))
        (check! (str name ": exactly one stylesheet applies") (when (= 1 (count (:sheets seen))) seen))
        (check! (str name ": every code colour reads on its background (contrast >= 3)")
                (when (and (pos? (:tokens seen 0)) (>= (:contrast seen 0) 3)) seen)))
      @results
      (finally (stop)))))

(defn -main [& _]
  (let [shots (or (System/getenv "VARV_E2E_SHOTS") (str (fs/create-temp-dir {:prefix "varv-phone-look-e2e"})))
        d (#'varv.laptop-e2e/chrome)
        failed (atom 0)]
    (fs/create-dirs shots)
    (try
      (doseq [[what ok v] (walk d shots)]
        (when-not ok (swap! failed inc))
        (println (if ok "  ok  " "  FAIL") what (if ok "" (pr-str v))))
      (println "screenshots in" shots)
      (catch Exception e
        (swap! failed inc)
        (println "  FAIL stopped:" (pr-str e)))
      (finally ((:close d))))
    (System/exit (if (zero? @failed) 0 1))))
