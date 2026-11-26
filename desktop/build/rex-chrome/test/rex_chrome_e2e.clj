(ns rex-chrome-e2e
  "A Chrome pane end to end on a throwaway Rex server (rexmux.testserver, its
  own HOME and socket) with this checkout's desktop/configs/rex/init.lua, and
  a fake ext-reload hub standing in for Chrome's helper (no browser, no window
  manager). The pane runs the real desktop/bin/rex-chrome. Then:
  - it opens a window with its URL, titles the pane with the page, claims the
    window for its block and is trusted for resume;
  - a new tab and page reach its state file and title;
  - after a power cut it is back and adopts the same window, opening none;
  - after Chrome restarts it adopts the window Chrome restored with its tabs;
  - closing the window ends the pane and forgets its state; closing the pane
    closes its window.

    bb e2e    (from desktop/build/rex-chrome)"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [org.httpkit.server :as http]
            [rexmux.testserver :as ts]))

(def ^:private checkout (str (fs/canonicalize (fs/path (fs/parent *file*) ".." ".." ".." ".."))))

(def results (atom []))
(defn- check! [name ok & [detail]]
  (swap! results conj {:name name :ok (boolean ok)})
  (println (if ok "PASS" "FAIL") name (if (and detail (not ok)) (str "- " detail) ""))
  ok)

(defn- wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 250) (recur (+ t 250))))))

;; ---- the fake helper: Chrome's windows, and every op it was asked ----

(def chrome (atom {:windows [] :next 100 :ops []}))

(defn- tab [url & [active]] {:url url :title (str "Page " (last (str/split url #"/"))) :active (boolean active)})

(defn- answer [{:keys [op urls windowId]}]
  (swap! chrome update :ops conj [op (or urls windowId)])
  (case op
    "windows" {:ok true :windows (:windows @chrome)}
    "window-open" (let [id (:next (swap! chrome update :next inc))
                        w {:id id :type "normal" :incognito false
                           :tabs (vec (map-indexed #(tab %2 (zero? %1)) (or (seq urls) ["chrome://newtab"])))}]
                    (swap! chrome update :windows conj w)
                    {:ok true :window w})
    "window-focus" {:ok true}
    "window-close" (do (swap! chrome update :windows (fn [ws] (vec (remove #(= windowId (:id %)) ws)))) {:ok true})
    {:ok false :error "unknown"}))

(defn- hub! []
  (http/run-server (fn [req] {:status 200 :headers {"content-type" "application/json"}
                              :body (json/generate-string (answer (json/parse-string (slurp (:body req)) true)))})
                   {:ip "127.0.0.1" :port 0 :legacy-return-value? false}))

(defn- opens [] (count (filter #(= "window-open" (first %)) (:ops @chrome))))

;; ---- the Rex side ----

(defn- home! [root port]
  (spit (str root "/.bash_profile")
        (str "export PATH=" checkout "/desktop/bin:" (System/getenv "PATH") "\n"
             "export EXT_RELOAD_PORT=" port "\n"
             "export REX_CHROME_LAUNCHER=true REX_CHROME_WM=none\n"
             "export REX_CHROME_LOG=" root "/rex-chrome.log\n")))

(defn- start! [root]
  (ts/start! {:root root :restore true :config (slurp (str checkout "/desktop/configs/rex/init.lua"))}))

(defn- call [s block method] (json/parse-string (:out (ts/rex! s "block" "call" "-b" block method)) true))
(defn- trusted [s block] (some #(when (and (:chosen %) (:trusted %)) (:command %)) (:records (call s block "program_resume_records"))))
(defn- title [s block] (:title (call s block "title")))
(defn- blocks [s] (set (str/split-lines (:out (ts/rex! s "block" "ls" "-A" "-q" "--short=false")))))
(defn- screen [s block] (:out (ts/rex! s "capture" "-b" block)))

(defn- pane! [s label line]
  (let [b (-> (ts/rex! s "new" label "--json") :out (json/parse-string true) :initial_windows first :block_ids first)]
    (wait-for 5000 #(re-find #"\$ $" (str/trimr (screen s b))))
    (ts/rex! s "send" "-b" b (str "exec " line "\n"))
    b))

(defn- claim [root block] (try (edn/read-string (slurp (str root "/run/rex-chrome/" block ".edn"))) (catch Exception _ nil)))
(defn- states [root] (vec (fs/glob (str root "/.local/state/rex-chrome") "*.edn")))
(defn- state [root] (some-> (first (states root)) str slurp edn/read-string))
(defn- window [id] (some #(when (= id (:id %)) %) (:windows @chrome)))

(defn run! []
  (let [root (str (fs/create-temp-dir {:prefix "rex-chrome-e2e-"}))
        srv (hub!)
        _ (home! root (http/server-port srv))
        s (atom (start! root))]
    (try
      (let [b (pane! @s "web" "rex-chrome https://example.test/a")
            w (wait-for 15000 #(first (:windows @chrome)))]
        (check! "the pane opens a Chrome window with its URL" (= ["https://example.test/a"] (mapv :url (:tabs w))) (pr-str @chrome))
        (check! "the pane is titled with the page" (wait-for 10000 #(= "Page a" (title @s b))) (title @s b))
        (check! "it claims the window for its block" (wait-for 5000 #(= (:id w) (:window (claim root b)))))
        (check! "Rex trusts its resume command"
                (wait-for 10000 #(let [c (trusted @s b)] (and (= ["rex-chrome" "--resume"] (take 2 c)) (str/starts-with? (nth c 2) (str root "/.local/state/rex-chrome/")))))
                (pr-str (call @s b "program_resume_records")))
        ;; The person opens a tab and goes to it.
        (swap! chrome update :windows (fn [ws] (mapv #(if (= (:id w) (:id %)) (assoc % :tabs [(tab "https://example.test/a") (tab "https://example.test/b" true)]) %) ws)))
        (check! "a new tab reaches the state file" (wait-for 8000 #(= ["https://example.test/a" "https://example.test/b"] (:urls (state root)))) (pr-str (state root)))
        (check! "and the title" (wait-for 8000 #(= "Page b" (title @s b))))
        (ts/kill! @s)
        (reset! s (start! root))
        (check! "after a power cut the pane is back on the same window, opening none"
                (wait-for 20000 #(and (= (:id w) (:window (claim root b))) (= "Page b" (title @s b))))
                (pr-str [(:ops @chrome) (try (claim root b) (catch Exception e (ex-message e)))]))
        (check! "no second window opened" (= 1 (opens)) (pr-str (:ops @chrome)))
        ;; Chrome restarts: its windows are new ones, restored with their tabs.
        (swap! chrome (fn [c] (assoc c :windows (mapv #(assoc % :id 7) (:windows c)))))
        (check! "after Chrome restarts it adopts the restored window" (wait-for 10000 #(= 7 (:window (claim root b)))) (pr-str (claim root b)))
        (check! "still without opening one" (= 1 (opens)))
        ;; The person closes the window.
        (check! "the block list names the pane" ((blocks @s) b) (pr-str (blocks @s)))
        (swap! chrome assoc :windows [])
        (check! "closing the window ends the pane" (wait-for 10000 #(not ((blocks @s) b))) (pr-str [(screen @s b) (call @s b "process")]))
        (check! "and forgets its state" (empty? (states root)) (pr-str (states root)))
        ;; A second pane, which the person closes.
        (let [b2 (pane! @s "web2" "rex-chrome https://example.test/c")
              w2 (wait-for 15000 #(first (:windows @chrome)))]
          (wait-for 5000 #(claim root b2))
          (ts/rex! @s "block" "close" b2)
          (check! "closing the pane closes its window" (wait-for 10000 #(nil? (window (:id w2)))) (pr-str (:ops @chrome)))))
      (catch Throwable e (check! "no exception" false (ex-message e)))
      (finally (when (some (complement :ok) @results) (println (slurp (str root "/rex-chrome.log")))) (ts/stop! @s) (http/server-stop! srv)))
    (every? :ok @results)))

(defn -main [& _]
  (System/exit (if (run!) 0 1)))
