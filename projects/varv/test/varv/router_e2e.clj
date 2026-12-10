;; The Router view (T411) in headless Chrome at an iPhone's size, against a
;; throwaway Router conversation that rolled over once (T267).
(ns varv.router-e2e
  "The Router's conversation on the phone (T411): headless Chrome with iPhone
  emulation reads a Router transcript of two sessions from the bottom, scrolls
  back through both, sees what the Router writes arrive over the page's event
  stream, opens tool calls, and follows thread and Worker ids. `bb
  test:router-e2e` runs it; VARV_E2E_SHOTS names where its screenshots go."
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [varv.conversation :as conversation]
            [varv.perf :as perf]
            [varv.transcript :as transcript]
            [varv.web :as web]
            [cheshire.core :as json]
            [clojure.string :as str]
            [org.httpkit.server :as server]))

(def ^:private login "owner@example.com")

(defn- call-msg
  "An assistant turn that runs CODE, and its result OUT."
  [n code out]
  (let [id (str "toolu_" n)]
    [{:role "assistant" :content ""
      :tool_calls [{:id id :type "function" :function {:name "clojure" :arguments (json/generate-string {:code code})}}]}
     {:role "tool" :tool_call_id id :content out}]))

(defn- turn [n]
  (concat [{:role "user" :content (str "[Mail 00000000" n "-o" n "] o" n " [phone] question " n)}]
          (call-msg n (str "(super-threads)\n;; turn " n) (str/join "\n" (repeat 60 (str "=> long output of turn " n))))
          [{:role "assistant" :content (str "Answer " n ": **done**, see T403 and W560, and /home/me/notes/turn-" n ".txt.")}]))

(defn- fixture!
  "Conversations with a Router of two sessions, 300 and 102 messages, and an
  ended Worker W560. Returns {:root :newest}."
  []
  (let [root (str (fs/create-temp-dir {:prefix "varv-router-e2e"}))
        first-dir (conversation/dir root web/router-id)
        msgs (vec (mapcat turn (range 100)))]
    (transcript/append! first-dir {:role "user" :content "[Mail 0000000000-o0] o0 [popup] the very first question"})
    (run! #(transcript/append! first-dir %) (subvec msgs 0 299))
    (let [newest (conversation/continue! first-dir "20261210-000000-000")]
      (run! #(transcript/append! newest %) (subvec msgs 299))
      (transcript/append! newest {:role "assistant" :content "The newest answer, about ~/guix/Makefile and https://example.com/x."})
      (transcript/append! (conversation/dir root "super-W560") {:role "assistant" :content "Worker W560 reporting"})
      {:root root :newest newest})))

(defn- serve!
  "The app on a free loopback port over ROOT's conversations, as the phone
  reaches it: the login Tailscale adds, and the https origin it serves under."
  [root]
  (let [port (+ 20000 (rand-int 20000))
        super-dir (str (fs/create-temp-dir))
        h (web/handler root (constantly login) super-dir (constantly {}) (constantly {}))
        unwatch (web/watch-router! root super-dir)
        stop (server/run-server (fn [req]
                                  (h (-> req
                                         (assoc-in [:headers "tailscale-user-login"] login)
                                         (update-in [:headers "origin"] #(some-> % (str/replace #"^http:" "https:"))))))
                                {:ip "127.0.0.1" :port port})]
    {:url (str "http://127.0.0.1:" port "/") :stop (fn [] (unwatch) (stop))}))

(defn- chrome []
  (let [port (+ 9400 (rand-int 400))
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
     :shot (fn [file] (let [{:keys [data]} (send! "Page.captureScreenshot" {:format "png"} 5000)]
                        (fs/write-bytes file (.decode (java.util.Base64/getDecoder) ^String data))))
     :close (fn [] ((:close! conn)) (#'perf/stop! c))}))

(defn- wait!
  "Poll JS in D until it is truthy, for up to MS; its last value."
  [d js & [ms]]
  (let [deadline (+ (System/currentTimeMillis) (or ms 20000))]
    (loop []
      (let [v (try ((:eval d) js) (catch Exception _ nil))]
        (if (or v (> (System/currentTimeMillis) deadline)) v (do (Thread/sleep 150) (recur)))))))

(def ^:private requests
  "The Router pages the browser fetched, as [query bytes]."
  "performance.getEntriesByType('resource').filter(r => r.name.includes('/api/agents/router/messages')).map(r => [new URL(r.name).search, r.encodedBodySize])")

(defn- walk
  "Read the Router through D; [[check passed? detail] ...]."
  [d shots]
  (let [{:keys [root newest]} (fixture!)
        {:keys [url stop]} (serve! root)
        results (atom [])
        check! (fn [what v] (swap! results conj [what (boolean v) v]) v)
        shot! (fn [n] (try ((:shot d) (str (fs/path shots n))) (catch Exception _ nil)))]
    (try
      ((:go d) url)
      (check! "the inbox links the Router" (wait! d "document.querySelector('.lh a[href=\"#router\"]') !== null"))
      ((:eval d) "document.querySelector('.lh a[href=\"#router\"]').click()")
      (check! "the Router view opens on its newest message"
              (wait! d "[...document.querySelectorAll('.message')].pop()?.textContent.includes('The newest answer')"))
      (check! "scrolled to the bottom"
              (wait! d "(() => { const t = document.getElementById('thread'); return t.scrollHeight - t.scrollTop - t.clientHeight < 4; })()" 5000))
      (check! "the stream is live" (wait! d "document.querySelector('.router .live').textContent === 'live'"))
      (let [first-load ((:eval d) requests)]
        (check! "the first open fetches pages, not the transcript"
                (and (seq first-load) (every? #(< (second %) 150000) first-load)
                     (< ((:eval d) "document.querySelectorAll('.message').length") 300)
                     first-load)))
      (check! "the person's message shows its origin"
              ((:eval d) "[...document.querySelectorAll('.message.user')].pop().querySelector('.origin').textContent === 'phone'"))
      (check! "and not the mail header"
              ((:eval d) "![...document.querySelectorAll('.message.user')].some(m => m.textContent.includes('[Mail'))"))
      (check! "tool calls start folded"
              ((:eval d) "(() => { const ds = [...document.querySelectorAll('details.tool')]; return ds.length > 0 && ds.every(x => !x.open); })()"))
      (check! "Markdown is rendered" ((:eval d) "document.querySelector('.message.assistant strong')?.textContent === 'done'"))
      (check! "a path selects whole"
              ((:eval d) "getComputedStyle(document.querySelector('.message span.path')).userSelect === 'all'"))
      (check! "a URL is a link" ((:eval d) "document.querySelector('.message a[href=\"https://example.com/x\"]') !== null"))
      (check! "nothing is wider than the phone"
              ((:eval d) "document.documentElement.scrollWidth <= window.innerWidth && document.getElementById('thread').scrollWidth <= document.getElementById('thread').clientWidth"))
      (shot! "router-bottom.png")
      ((:eval d) "(() => { const s = [...document.querySelectorAll('details.tool')].pop(); s.open = true; s.scrollIntoView(); return true; })()")
      (check! "an opened tool call shows its code and its result"
              (wait! d "(() => { const s = [...document.querySelectorAll('details.tool')].pop(); return s.textContent.includes('(super-threads)') && s.textContent.includes('=> long output'); })()"))
      (check! "its long output scrolls inside a fold"
              ((:eval d) "(() => { const p = [...[...document.querySelectorAll('details.tool')].pop().querySelectorAll('pre')].pop(); return p.scrollHeight > p.clientHeight; })()"))
      (shot! "router-tool.png")
      (transcript/append! newest {:role "assistant" :content "Written while you watched, about T999."})
      (check! "what the Router writes arrives without a reload"
              (wait! d "[...document.querySelectorAll('.message')].some(m => m.textContent.includes('Written while you watched'))" 8000))
      (check! "scrolling up keeps loading history, back into the first session"
              (loop [n 0]
                (let [done ((:eval d) "document.querySelector('.message.user')?.textContent.includes('the very first question')")]
                  (cond done n
                        (> n 60) false
                        :else (do ((:eval d) "(() => { document.getElementById('thread').scrollTop = 0; document.getElementById('thread').dispatchEvent(new Event('scroll')); return true; })()")
                                  (Thread/sleep 250)
                                  (recur (inc n)))))))
      (check! "its origin is the popup" ((:eval d) "document.querySelector('.message.user .origin').textContent === 'popup'"))
      (check! "each page came on its own" (let [rs ((:eval d) requests)] (and (< 3 (count (filter #(str/includes? (first %) "before=") rs))) rs)))
      (check! "no earlier button is left at the start" ((:eval d) "document.querySelector('.earlier') === null"))
      (shot! "router-top.png")
      ((:eval d) "document.querySelector('.message a.ref[href=\"#T403\"]').click()")
      (check! "a thread id opens its thread" (wait! d "location.hash === '#T403' && document.querySelector('.detail') !== null" 5000))
      ((:eval d) "history.back()")
      (check! "back returns to the Router" (wait! d "location.hash === '#router' && document.querySelector('.router') !== null" 5000))
      ((:eval d) "document.querySelector('.message a.ref[href=\"#s/super-W560\"]').click()")
      (check! "a Worker id opens its transcript, though it ended"
              (wait! d "location.hash === '#s/super-W560' && [...document.querySelectorAll('.message')].some(m => m.textContent.includes('Worker W560 reporting'))" 8000))
      @results
      (finally (stop)))))

(defn -main [& _]
  (let [shots (or (System/getenv "VARV_E2E_SHOTS") (str (fs/create-temp-dir {:prefix "varv-router-e2e"})))
        d (chrome)
        failed (atom 0)]
    (fs/create-dirs shots)
    (try
      (println "Chrome (iPhone emulation)")
      (doseq [[what ok v] (walk d shots)]
        (when-not ok (swap! failed inc))
        (println (if ok "  ok  " "  FAIL") what (if ok "" (pr-str v))))
      (catch Exception e
        (swap! failed inc)
        (println "  FAIL stopped:" (pr-str e)))
      (finally ((:close d))))
    (println "screenshots:" shots)
    (System/exit (if (zero? @failed) 0 1))))
