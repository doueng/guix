(ns varv.main
  "Command line entry: the terminal front end, or varv acp for agent-shell."
  (:require [varv.sysenv :as sysenv]
            [babashka.fs :as fs]
            [varv.acp :as acp]
            [varv.conversation :as conversation]
            [varv.inbox :as inbox]
            [varv.models :as models]
            [varv.session :as session]
            [varv.super.client :as super]
            [varv.super.host :as host]
            [varv.super.notify :as notify]
            [varv.super.pane :as pane]
            [varv.super.sandbox :as sandbox]
            [varv.super.voice :as voice]
            [varv.transcript :as transcript]
            [varv.web :as web]
            [clojure.string :as str])
  (:import [org.jline.reader EndOfFileException LineReader LineReaderBuilder UserInterruptException]
           [org.jline.terminal TerminalBuilder]))

(defn- conversation-dir
  [resume id]
  (let [root (conversation/base)
        saved (conversation/saved root)]
    (cond (and (nil? resume) id) (let [dir (conversation/dir root id)]
                                   (if (conversation/saved? dir) (conversation/continuation dir) dir))
          (nil? resume) (conversation/dir root (transcript/new-id))
          (= "last" resume) (conversation/continuation (or (last saved) (throw (ex-info "No conversation to resume" {}))))
          (some #{(conversation/dir root resume)} saved) (conversation/continuation (conversation/dir root resume))
          :else (throw (ex-info (str "No conversation " resume " under " root) {})))))

(defn- dim [s] (str "\u001b[2m" s "\u001b[0m"))

(defn- cache-note [{:keys [cache ratio]}]
  (case cache
    :cold "cache cold"
    :miss (format "cache MISS, %.0f%% cached" (* 100 ratio))
    :hit (format "%.0f%% cached" (* 100 ratio))))

(defn- print-event [{:keys [type] :as ev}]
  (case type
    :text (do (print (:text ev)) (flush))
    :thought (do (print (dim (:text ev))) (flush))
    :tool-call (println (str "\n" (dim (str "[clojure]\n" (:code ev)))))
    :tool-result (println (dim (str/join "\n" (take 15 (str/split-lines (:text ev))))))
    :usage (when-let [r (:request ev)]
             (println (str "\n" (dim (format "[context %s%s, %s, $%.4f]" (or (:used ev) "?")
                                               (if (:size ev) (str "/" (:size ev)) "")
                                               (cache-note r) (double (:spent ev)))))))
    :model nil))

(defn- parse-args [args]
  (loop [[flag value & more] args opts {}]
    (case flag
      nil opts
      "--model" (recur more (assoc opts :model value))
      "--resume" (recur more (assoc opts :resume value))
      "--id" (recur more (assoc opts :id value))
      (throw (ex-info (str "Usage: varv [acp] [--model PROVIDER/MODEL] [--resume ID|last] [--id ID]; unknown " flag) {})))))

(defn- terminal [args]
  (let [{:keys [model resume id]} (parse-args args)
        dir (conversation-dir resume id)
        router? (= "router" (sysenv/getenv "VARV_ROLE"))
        s (session/new-session {:dir dir
                                :init (or (sysenv/getenv "VARV_INIT") (str (fs/path (sysenv/app-dir (fs/expand-home "~/.config")) "init.clj")))
                                :model (or model (models/default-model))
                                :make-engine models/engine
                                :sandbox? router?
                                :eval-wrapper (when router? sandbox/wrap-code)
                                :emit print-event
                                :notes (when resume ["This conversation resumed in a new REPL, so earlier live definitions are gone."])})
        _ (some-> (session/start-repl! s) println)
        reader (-> (LineReaderBuilder/builder)
                   (.terminal (-> (TerminalBuilder/builder) (.system true) (.build)))
                   (.variable LineReader/HISTORY_FILE (fs/path (super/data-dir) "history"))
                   (.build))
        turn (Object.)
        prompt! (fn [text & opts]
                  (locking turn
                    (try (apply session/prompt! s text opts)
                         (catch Exception e (println (str "\n" (ex-message e)))))
                    (println)))
        poller (promise)
        _ (deliver poller (inbox/start! {:root (conversation/root dir) :project (str (fs/cwd))
                                         :deliver (session/mailbox-handler
                                                   s {:prompt! prompt!
                                                      :show! #(.printAbove reader (str (dim "[mailbox] ") %))
                                                      :ack! #(inbox/ack! @poller %)})}))]
    (sun.misc.Signal/handle (sun.misc.Signal. "INT")
                            (reify sun.misc.SignalHandler (handle [_ _] (session/interrupt! s))))
    (println (dim (str "varv " (fs/file-name dir) " " (:model @s) " nREPL " (:port (:repl @s)) "  /help lists commands")))
    (try
      (loop []
        (let [line (try (str/trim (.readLine reader "> "))
                        (catch UserInterruptException _ "")
                        (catch EndOfFileException _ nil))]
          (cond (or (nil? line) (= "/quit" line)) nil
                (str/blank? line) (recur)
                :else (do (prompt! line) (recur)))))
      (finally
        (inbox/stop! @poller)
        (session/close! s)
        (shutdown-agents)))))

(defn- super-main [[command & args :as all]]
  (case command
    "serve" ((requiring-resolve 'varv.super/-main) {:serve-web! web/serve!})
    "host" (host/serve!)
    "start-router" (prn (host/start-router! (super/super-dir)))
    "notify-test" (let [critical (some #{"--critical"} args) [t ask] (remove #{"--critical"} args)]
                    (notify/manual-check! t ask 60000 (if critical :critical :normal)))
    (apply super/-main all)))

(defn -main [& args]
  (case (first args)
    "acp" (let [{:keys [resume id]} (parse-args (rest args))]
            (acp/-main (when (or resume id) (conversation-dir resume id))))
    "web" (web/-main (super/data-dir))
    "super" (super-main (rest args))
    "say" (apply voice/-main (rest args))
    "image" (apply (requiring-resolve 'varv.image/-main) (rest args))
    "inbox" (apply pane/-main (rest args))
    "goal" (apply super/goal-main (rest args))
    "ready" (apply super/ready-main (rest args))
    "queue" (apply (requiring-resolve 'varv.queue/-main) (rest args))
    (terminal args)))
