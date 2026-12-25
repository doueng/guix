#!/usr/bin/env snabb
;; Utkik's wiring in this repo: stow links its bin into ~/.local/bin, the
;; Antigravity hooks call only commands stow provides, the policy names its
;; checkout, and the hook stays silent with no daemon. Before the first stow
;; ~/.local/bin/utkik may be absent; once present it must point into the checkout.
;; agy must have the `server run` its Shepherd service starts.
;; agy acp must take the flags utkik starts it with (agy-acp-live.bb, under
;; make verify, runs the real handshake).
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(def home (str (fs/home)))
(def repo (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(classpath/add-classpath (str repo "/desktop/lib"))
(require '[stow])

(def failures (atom 0))
(defn check [label ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (if ok "ok  " "FAIL") label (if ok "" (str "  " detail))))
(defn real [p] (try (str (fs/real-path p)) (catch Exception _ nil)))

(def utkik (stow/checkout home :utkik))
(def bin (str home "/.local/bin"))
(def packages (stow/packages (str repo "/desktop") home (stow/checkout home :varv) utkik))

(defn provided
  "File names stow links into TARGET, from packages whose directory exists."
  [target]
  (set (for [{:keys [dir package] t :target} packages :when (= t target)
             :let [src (fs/path dir package)] :when (fs/directory? src)
             f (fs/list-dir src) :when (fs/regular-file? f)]
         (str (fs/file-name f)))))

(check "the utkik checkout has bin/utkik and bin/utkik-agy-hook"
       (every? #(fs/executable? (fs/path utkik "bin" %)) ["utkik" "utkik-agy-hook"]) utkik)
(check "stow-home links both into ~/.local/bin"
       (every? (provided bin) ["utkik" "utkik-agy-hook"]) (sort (provided bin)))
(check "stow-home --check passes with the utkik package"
       (zero? (:exit (p/shell {:continue true :out :string :err :string} "snabb" (str repo "/desktop/stow-home") "--check"))))
(check "stow-home still passes when the utkik checkout is missing"
       (zero? (:exit (p/shell {:continue true :out :string :err :string
                               :extra-env {"UTKIK_CHECKOUT" (str (fs/create-temp-dir) "/none")}}
                              "snabb" (str repo "/desktop/stow-home") "--check"))))
(check "~/.local/bin/utkik, once linked, runs from the checkout"
       (or (not (fs/exists? (str bin "/utkik"))) (= (real (str bin "/utkik")) (real (str utkik "/bin/utkik"))))
       (real (str bin "/utkik")))

(let [hooks (json/parse-string (slurp (str repo "/desktop/configs/antigravity/hooks.json")))
      flat #{"SessionStart" "PreInvocation" "PostInvocation" "Stop"}
      grouped #{"PreToolUse" "PostToolUse"}
      ;; Tool events wrap their handlers in {matcher, hooks}; the others list them directly.
      handlers (for [[_ events] hooks [ev hs] events h (if (grouped ev) (mapcat #(get % "hooks") hs) hs)] [ev h])
      cmds (map (comp #(get % "command") second) handlers)]
  (check "every hook is a known event's command handler with a timeout"
         (every? (fn [[ev h]] (and (or (flat ev) (grouped ev)) (= "command" (get h "type")) (pos-int? (get h "timeout")))) handlers)
         (vec handlers))
  (check "every hook command is a ~/.local/bin program stow provides"
         (every? #(when-let [[_ n] (re-find #"^~/\.local/bin/(\S+)" (str %))] ((provided bin) n)) cmds)
         (vec cmds))
  (check "the utkik-inbox group marks a session's start, a turn's start and end, and a question to the owner"
         (= {"SessionStart" ["~/.local/bin/utkik-agy-hook start"] "PreInvocation" ["~/.local/bin/utkik-agy-hook pre"]
             "PreToolUse" ["~/.local/bin/utkik-agy-hook tool"] "Stop" ["~/.local/bin/utkik-agy-hook stop"]}
            (into {} (for [[ev hs] (get hooks "utkik-inbox")]
                       [ev (mapv #(get % "command") (if (grouped ev) (mapcat #(get % "hooks") hs) hs))]))))
  ;; agy reads {} from PreToolUse as allow, so the hook may only meet tools that ask the owner.
  (check "PreToolUse hooks match only the tools that ask the owner"
         (every? #(re-matches #"ask_[a-z_]+(\|ask_[a-z_]+)*" (str (get % "matcher")))
                 (for [[_ events] hooks g (get events "PreToolUse")] g))))

(let [data (str (fs/create-temp-dir))
      env {"UTKIK_DATA_DIR" data "UTKIK_PORT" "1"}
      run (fn [in & argv] (apply p/shell {:continue true :in in :out :string :err :string :extra-env env} argv))]
  (doseq [phase ["start" "pre" "tool" "stop"]]
    (let [r (run "{\"conversationId\":\"c1\",\"cwd\":\"/tmp\"}" (str utkik "/bin/utkik-agy-hook") phase)]
      (check (str "utkik-agy-hook " phase " answers {} with no daemon")
             (and (zero? (:exit r)) (= "{}" (str/trim (:out r)))) r)))
  (let [h (p/shell {:continue true :out :string :err :string} "agy" "acp" "--help")]
    ;; utkik.conn.agy-acp/default-argv; the live handshake is agy-acp-live.bb
    (check "agy acp takes the flags utkik's :agy connector starts it with"
           ;; agy prints its help on stderr
           (every? #(str/includes? (str (:out h) (:err h)) %) ["Usage: agy acp" "--process-per-session" "--dangerously-skip-permissions"])
           (str "exit " (:exit h))))
  (let [h (p/shell {:continue true :out :string :err :string} "agy" "server" "--help")]
    (check "agy has the server run command the agy-server Shepherd service runs"
           (re-find #"(?m)^\s+run\s.*foreground" (str (:out h) (:err h)))
           (str "exit " (:exit h))))
  (check "utkik has the serve command the Shepherd service runs"
         (str/includes? (:out (run "" (str utkik "/bin/utkik") "help")) "serve"))
  (fs/delete-tree data))

(let [policy (edn/read-string (slurp (str repo "/desktop/configs/varv/policy.edn")))
      {r :repo sd :subdir c :check} (get-in policy [:projects "utkik"])
      r (some-> r (str/replace-first #"^~" home))
      d (if (and r sd) (str r "/" sd) r)]
  (check "the policy's utkik project names the monorepo projects/utkik dir (or stow checkout)"
         (and d (or (= (real d) (real utkik))
                    (= d (str home "/guix/projects/utkik"))))
         d)
  (check "its check is configured" (and r (not (str/blank? c))) c))

(System/exit (if (zero? @failures) 0 1))
