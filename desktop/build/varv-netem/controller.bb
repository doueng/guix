;; A throwaway varv super controller for varv-netem, run inside the harness's
;; private user and network namespace:
;;   bb --config ~/projects/varv/bb.edn controller.bb ROOT WEB-PORT
;; The real controller (varv.super/start!) and website (varv.web/serve!) on
;; ROOT's own state dir, with a launch that opens no session, runs no wf, jj or
;; Emacs, and records each Worker's token in ROOT/opened.ednl, so the harness's
;; fake Workers can act as them. The sessions io ends and kills nothing, so a
;; Worker that finishes never reaches the host or a process of the person's.
;; It prints READY once it listens, and serves its state on a second loopback
;; port (ROOT/inspect-port) for the harness's invariant checks.
(require '[babashka.fs :as fs]
         '[varv.super :as super]
         '[varv.super.model :as model]
         '[clojure.edn :as edn]
         '[clojure.java.io :as io])
(import '[java.net ServerSocket InetAddress])

(let [[root web-port] *command-line-args*
      dir (str (fs/path root "data" "varv" "super"))
      conversations (str (fs/path root "data" "varv" "conversations"))
      opened (str (fs/path root "opened.ednl"))
      c (super/start!
         {:dir dir :conversations conversations
          :scan-ms (or (some-> (System/getenv "VARV_NETEM_SCAN_MS") parse-long) 100)
          :policy {:notify-delay-seconds 0}
          :launch {:workspace! (fn [_ w] (str (fs/create-dirs (fs/path root "ws" (str (:thread w) "-" (:generation w))))))
                   :wf-start! (fn [_ w] (str "run-" (:id w)))
                   :wf-close! (constantly nil)
                   :open! (fn [spec]
                            (locking opened
                              (spit opened (str (pr-str (select-keys spec [:conversation :token])) "\n") :append true))
                            (str "buf-" (:conversation spec)))
                   :land! (fn [_] {:landed nil}) :retire! (constantly nil) :release! (constantly nil)}
          :sessions {:live (constantly []) :end! (constantly nil) :kill! (constantly true)
                     :machine (constantly {}) :sweep! nil}
          :web {:port (parse-long web-port) :owner (constantly "owner") :publish? false}})
      violations (try (requiring-resolve 'varv.super-property-test/violations) (catch Exception _ nil))
      inspect (ServerSocket. 0 50 (InetAddress/getByName "127.0.0.1"))
      report (fn []
               (let [st @(:state c)
                     streams @@(resolve 'varv.web/streams)]
                 {:outbox (mapv #(-> (select-keys % [:id :state :conversation :message :delivery :thread :text]) (update :text (fn [t] (some-> t str (subs 0 (min 300 (count (str t)))))))) (vals (:outbox st)))
                  :workers (mapv #(select-keys % [:id :thread :state :conversation]) (vals (:workers st)))
                  :threads (mapv #(select-keys % [:id :title :worker]) (vals (:threads st)))
                  :violations (when violations
                                (vec (violations st 1000 (set (keys (:workers st))))))
                  :in-flight @(:in-flight c)
                  :web-in-flight (some-> (:web c) deref :in-flight deref)
                  :streams (reduce + 0 (map count (vals streams)))
                  :jvm-threads (Thread/activeCount)}))]
  (spit (str (fs/path root "inspect-port")) (str (.getLocalPort inspect)))
  (doto (Thread. #(while true
                    (try (with-open [s (.accept inspect)
                                     w (io/writer (.getOutputStream s))]
                           (.write w (pr-str (report)))
                           (.write w "\n")
                           (.flush w))
                         (catch Exception e (binding [*out* *err*] (println "inspect:" (ex-message e)))))))
    (.setDaemon true) (.start))
  (.addShutdownHook (Runtime/getRuntime) (Thread. #(try (super/stop! c) (catch Exception _))))
  ;; The web server starts on its own thread; READY waits for it.
  (loop [n 0] (when (and (nil? @(:web c)) (< n 200)) (Thread/sleep 25) (recur (inc n))))
  (println "READY" (slurp (str (fs/path dir "port"))) web-port (.pid (ProcessHandle/current)))
  (flush)
  @(promise))
