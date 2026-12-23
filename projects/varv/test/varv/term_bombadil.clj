(ns varv.term-bombadil
  "Bombadil drives the phone's Term tab (T571) in headless Chrome at an
  iPhone's size, against a throwaway kaj daemon running bash in a temp root,
  and checks the properties of test/bombadil/term.ts on every state: the
  screen never runs sideways off the phone, the keys and Send stay on screen,
  one cursor at most, the shown tab is the subscribed pane, and what the page
  shows is what kaj itself reads off the pane (`kaj ctl read`).

    bb test:term-bombadil [--time 90] [--keep]

  Nothing reaches your live stack: kaj runs on its own XDG_RUNTIME_DIR and
  HOME, and the app is served on a loopback port with the Tailscale login
  header added, as laptop_e2e does. Not in bb test. A failure prints the
  trace; `bombadil browser inspect TRACE` shows its states and screenshots."
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [babashka.process :as p]
            [clojure.string :as str]
            [varv.hermetic :as hermetic]))

(def ^:private here (fs/parent (fs/parent (fs/absolutize *file*))))
(def ^:private login "owner@example.com")

(defn- parse [args]
  (loop [[a v & more :as args] args o {:time 90 :keep false}]
    (case a
      nil o
      "--time" (recur more (assoc o :time (parse-long v)))
      "--keep" (recur (cons v more) (assoc o :keep true))
      (throw (ex-info (str "test:term-bombadil: unknown argument " a) {})))))

(defn- bombadil-bin []
  (or (some-> (fs/which "bombadil") str)
      (let [{:keys [exit out err]} (p/shell {:out :string :err :string :continue true :dir hermetic/guix-dir}
                                            "guix" "build" "-L" "modules" "-e" "(@ (engstrand packages bombadil) bombadil)")]
        (when-not (zero? exit) (throw (ex-info (str "building bombadil failed: " err) {})))
        (str (fs/path (last (str/split-lines (str/trim out))) "bin" "bombadil")))))

(defn- free-port []
  (with-open [s (java.net.ServerSocket. 0)] (.getLocalPort s)))

(defn- wait-until [what f ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (or (try (f) (catch Exception _ nil))
          (if (< (System/currentTimeMillis) deadline)
            (do (Thread/sleep 100) (recur))
            (throw (ex-info (str what " did not happen in " ms " ms") {})))))))

;; ---------------------------------------------------------------------------
;; The served app (a child process, so varv.kaj sees KAJ_SOCKET)
;; ---------------------------------------------------------------------------

(defn- kaj-read
  "The visible screen of PANE as kaj renders it to text, after its last SB
  scrollback rows: the oracle."
  [pane sb]
  (let [{:keys [exit out]} (p/shell {:out :string :err :string :continue true} "kaj" "ctl" "read" (str pane) (str sb))]
    (if (zero? exit) out "")))

(defn serve
  "Serve the app on loopback PORT as the phone reaches it through Tailscale,
  plus /__probe/screen?pane=N[&sb=K], kaj's own text of that pane (after K
  scrollback rows)."
  [port]
  (let [web-handler (requiring-resolve 'varv.web/handler)
        run-server (requiring-resolve 'org.httpkit.server/run-server)
        h (web-handler (str (fs/create-temp-dir)) (constantly login) (str (fs/create-temp-dir)) (constantly {}) (constantly {}))]
    (run-server (fn [{:keys [uri query-string] :as req}]
                  (if (= uri "/__probe/screen")
                    {:status 200 :headers {"content-type" "text/plain; charset=utf-8" "cache-control" "no-store"}
                     :body (kaj-read (or (second (re-find #"pane=(\d+)" (str query-string))) "1")
                                     (or (second (re-find #"sb=(\d+)" (str query-string))) "0"))}
                    (h (-> req
                           (assoc-in [:headers "tailscale-user-login"] login)
                           (update-in [:headers "origin"] #(some-> % (str/replace #"^http:" "https:")))))))
                {:ip "127.0.0.1" :port port})
    (println "term-bombadil: serving on" port)
    @(promise)))

;; ---------------------------------------------------------------------------
;; The run
;; ---------------------------------------------------------------------------

(def ^:private seed-script
  "What the first pane shows before Bombadil starts: scrollback, color, a
  long line, wide glyphs and a screenful, so the first states already hold
  something to check."
  (str "seq -f 'history row %g' 1 120; ls --color=always -la /etc | head -12; "
       "printf '\\e[1;31mbold red\\e[0m \\e[32mgreen\\e[0m \\e[4munderline\\e[0m \\e[7minverse\\e[0m \\e[38;5;208morange\\e[0m \\e[48;5;24m blue bg \\e[0m\\n'; "
       "printf '日本語 wide 😀 emoji\\n'; printf '%0150d\\n' 7\r"))

(defn- run! [{:keys [time keep]}]
  (let [root (str (fs/create-temp-dir {:prefix "varv-term-bombadil"}))
        home (str (fs/create-dirs (fs/path root "home")))
        sock (str (fs/path root "kaj" "kaj.sock"))
        bash (str (fs/which "bash"))
        _ (spit (str (fs/path home ".bashrc")) "PS1='\\W\\$ '\n")
        kenv (merge (into {} (remove (fn [[k _]] (re-find #"^(VARV_|WF_|KAJ_|WAYLAND_|SEGEL_|SGTG2_)" k))) (System/getenv))
                    {"XDG_RUNTIME_DIR" root "HOME" home "KAJ_SHELL" bash "TERM" "xterm-256color"
                     "KAJ_SOCKET" sock "XDG_STATE_HOME" (str (fs/path root "state"))})
        kctl (fn [& args] (apply p/shell {:env kenv :out :string :err :string :continue true} "kaj" "ctl" args))
        kaj (p/process {:env kenv :dir root :out (str (fs/path root "kaj.log")) :err :out} "kaj" "server")
        port (free-port)
        web (p/process {:env kenv :dir (str (fs/parent here)) :out (str (fs/path root "web.log")) :err :out}
                       "bb" "--config" (str (fs/path (fs/parent here) "bb.edn"))
                       "-e" (str "(require 'varv.term-bombadil) (varv.term-bombadil/serve " port ")"))
        devtools (free-port)
        chrome (atom nil)
        result (atom 1)
        trace (str (fs/path root "trace.bin"))]
    (try
      (wait-until "kaj's socket" #(fs/exists? sock) 10000)
      (kctl "tab.new")
      (kctl "tab.new")
      (wait-until "two panes" #(re-find #"\"id\":2" (:out (kctl "status"))) 10000)
      (kctl "input" "1" (.encodeToString (java.util.Base64/getEncoder) (.getBytes ^String seed-script "UTF-8")))
      (wait-until "the app" #(= 200 (:status (http/get (str "http://127.0.0.1:" port "/api/kaj/status") {:throw false}))) 60000)
      ;; Bombadil sets the size but not the touch screen, and without one the
      ;; page loads the desktop's look (index.html).
      (reset! chrome ((requiring-resolve 'varv.perf/chrome!) devtools
                      "--blink-settings=primaryHoverType=1,availableHoverTypes=1,primaryPointerType=2,availablePointerTypes=2"))
      (let [cmd [(bombadil-bin) "browser" "test-external"
                 "--remote-debugger" (str "http://127.0.0.1:" devtools) "--create-target"
                 "--width" "390" "--height" "844" "--device-scale-factor" "3"
                 "--instrument-javascript" "inline"
                 "--allow-url" (str "http://127.0.0.1:" port "/*")
                 "--time-limit" (str time "s") "--exit-on-violation"
                 "--output-path" trace "--output-path-overwrite"
                 (str "http://127.0.0.1:" port "/#term")
                 (str (fs/path here "bombadil" "term.ts"))]
            started (System/currentTimeMillis)
            {:keys [exit out err]} @(apply p/process {:out :string :err :string :in nil} cmd)
            text (str out "\n" err)]
        (spit (str (fs/path root "bombadil.log")) text)
        (reset! result exit)
        (println (str/join "\n" (take-last 60 (str/split-lines (str/trim text)))))
        (println (format "term-bombadil: exit %d after %d s" exit (quot (- (System/currentTimeMillis) started) 1000)))
        (when (or keep (not (zero? exit)))
          (println "root:" root)
          (println "trace:" trace "(bombadil browser inspect" trace ")"))
        exit)
      (finally
        (when @chrome ((requiring-resolve 'varv.perf/stop!) @chrome))
        (p/destroy-tree web)
        (p/destroy-tree kaj)
        (when-not (or keep (not (zero? @result))) (fs/delete-tree root))))))

(defn serve-main [{:keys [port]}]
  (serve (if (string? port) (parse-long port) port)))

(defn -main [& args]
  (System/exit (if (zero? (run! (parse args))) 0 1)))
