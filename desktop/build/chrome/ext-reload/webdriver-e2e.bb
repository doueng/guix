#!/usr/bin/env snabb
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str]
         '[org.httpkit.server :as http])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../../.."))))
(load-file (str root "/desktop/bin/chrome-unified"))

(def cfg (str (System/getProperty "user.home") "/.var/app/com.google.Chrome/webdriver-e2e-" (.pid (java.lang.ProcessHandle/current))))
(def fifo (str (fs/create-temp-dir {:prefix "webdriver-e2e-"})))
(def report (promise))
(def page "<!doctype html><script>fetch('/report', {method: 'POST', body: JSON.stringify({webdriver: navigator.webdriver})})</script>")
(def server (http/run-server (fn [req] (if (= "/report" (:uri req))
                                         (do (deliver report (json/parse-string (slurp (:body req)) true)) {:status 204})
                                         {:status 200 :headers {"content-type" "text/html"} :body page}))
                             {:port 0 :ip "127.0.0.1" :legacy-return-value? false}))
(def url (str "http://127.0.0.1:" (http/server-port server) "/"))

(defn mine []
  (keep #(when (try (str/includes? (slurp (str % "/environ")) cfg) (catch Exception _ false)) (str (fs/file-name %)))
        (filter #(re-matches #"\d+" (str (fs/file-name %))) (fs/list-dir "/proc"))))

(def extra ["--no-first-run" "--no-default-browser-check"])
(def pipe? (some? (pipe-dir extra)))
(def argv (let [[flatpak run & more] (command [url] {:plan :ok :hwdec? false :devtools? pipe? :extra extra})]
            (cond-> (into [flatpak run (str "--env=CHROME_CONFIG_HOME=" cfg)] more)
              pipe? (as-> a (do (chrome-devtools/prepare! fifo) (chrome-devtools/wrap a fifo))))))

(fs/create-dirs cfg)
(def log (str fifo ".log"))
(def chrome (p/process argv {:out :discard :err :write :err-file (fs/file log)}))
(def result (deref report 60000 :timeout))
(doseq [pid (mine)] (p/sh "kill" pid))
(Thread/sleep 1000)
(doseq [pid (mine)] (p/sh "kill" "-9" pid))
(http/server-stop! server)
(fs/delete-tree cfg)
(fs/delete-tree fifo)

(println "argv:" (str/join " " (remove #{url} argv)))
(when (= :timeout result) (println (slurp log)))
(fs/delete-if-exists log)
(let [ok (= {:webdriver false} result)]
  (println (if ok "PASS" "FAIL") "a page in your Chrome sees navigator.webdriver false:" (pr-str result))
  (System/exit (if ok 0 1)))
