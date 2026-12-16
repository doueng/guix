#!/usr/bin/env snabb
(require '[babashka.fs :as fs] '[clojure.string :as str])
(load-file (str (fs/parent (fs/real-path *file*)) "/switch.bb"))

(defn mk [root rel text] (let [p (fs/path root rel)] (fs/create-dirs (fs/parent p)) (spit (str p) text) (str p)))

(require '[survivors])

(defn proc! [root pid argv start & [exe]]
  (let [d (str root "/proc/" pid)]
    (fs/create-dirs d)
    (spit (str d "/cmdline") (str (str/join "\u0000" argv) "\u0000"))
    (spit (str d "/stat") (str pid " (x) S 1 " (str/join " " (concat (repeat 18 "0") [start "0"]))))
    (when exe (fs/create-sym-link (str d "/exe") exe))))

(def survive-results
  (let [d (str (fs/create-temp-dir {:prefix "survive-test"}))
        varv ["snabb" "--config" "/r/projects/varv/bb.edn" "-m" "varv.main"]]
    (proc! d 10 (conj varv "super" "serve") 100)
    (proc! d 11 (conj varv "super" "host") 100)
    (proc! d 13 (conj varv "acp" "--id" "router") 100)
    (proc! d 14 (conj varv "acp" "--id" "super-W1") 100)
    (proc! d 15 ["/gnu/store/x-rex/bin/rex" "server" "run" "--listen" "unix:///run/user/1000/rex/server.sock"] 100)
    (proc! d 16 ["/gnu/store/x-rex/bin/rex" "server" "run" "--listen" "unix:///tmp/t/rex.sock" "--state-dir" "/tmp/t"] 100)
    (let [reg (fn [pid m] (spit (str d "/tern/" pid ".edn") (pr-str (assoc m :pid pid))))]
      (fs/create-dirs (str d "/tern"))
      (proc! d 17 ["/gnu/store/x-tern/bin/tern" "notes.org"] 100 "/gnu/store/x-tern/bin/tern")
      (reg 17 {:init "/h/.config/tern/init.clj"})
      (proc! d 20 ["varv"] 100 "/gnu/store/x-tern/bin/tern")
      (reg 20 {:init "/h/.config/tern/init.clj" :varv "inbox"})
      (proc! d 21 ["tern" "--attach" "/run/user/1000/tern/pair-20.sock"] 100 "/gnu/store/x-tern/bin/tern")
      (proc! d 22 ["/gnu/store/x-tern/bin/tern" "/tmp/r/sample.org"] 100 "/gnu/store/x-tern/bin/tern")
      (reg 22 {:init "/tmp/r/home/.config/tern/init.clj"}))
    (proc! d 18 ["/gnu/store/x-roder/bin/roder" "run" "-c" "r.edn"] 100)
    (proc! d 19 ["claude" "--system-prompt" "varv.main super serve; rex server run"] 100)
    (let [opts {:tern-dir (str d "/tern") :tern-init "/h/.config/tern/init.clj"}
          before (survivors/snapshot d opts)
          by-id (into {} (map (juxt :id :pid)) before)
          r [["survive finds varv, the Router and Workers, the session's Rex, the Tern editor and roder, and no test server, prompt, varv view or test Tern"
              (= {"varv-super" 10 "varv-host" 11 "router" 13 "acp:super-W1" 14
                  "rex-server" 15 "tern" 17 "roder" 18}
                 by-id)]
             ["nothing lost, no problem" (empty? (survivors/problems before before))]
             ["a restarted Rex server, host or Tern, or a gone Worker, is a problem"
              (let [after (map #(cond-> % (#{"rex-server" "varv-host" "tern"} (:id %)) (assoc :start "999")) before)
                    after (remove #(= "acp:super-W1" (:id %)) after)]
                (= 4 (count (survivors/problems before after))))]
             ["varv-super, the Router and roder may restart, but must run again"
              (let [after (map #(cond-> % (#{"varv-super" "router" "roder"} (:id %)) (assoc :pid 99 :start "999")) before)]
                (and (empty? (survivors/problems before after))
                     (= 1 (count (survivors/problems before (remove #(= "router" (:id %)) after))))))]
             ["closing varv's Inbox pair or a test's Tern during the run is no problem; closing the Tern editor is (T433)"
              (let [gone! (fn [pids] (doseq [p pids] (fs/delete-tree (str d "/proc/" p))) (survivors/snapshot d opts))]
                (and (empty? (survivors/problems before (gone! [20 21 22])))
                     (= ["Tern (pid 17) was stopped or restarted"] (survivors/problems before (gone! [17])))))]]]
      (fs/delete-tree d)
      r)))

(def results
  (let [d (str (fs/create-temp-dir {:prefix "switch-test"}))
        src (str d "/repo") dst (str d "/snap/repo")]
    (mk src "src/main.zig" "x")
    (mk src ".jj/repo/store" "vcs")
    (mk src ".jj-workspaces/agy-tmp/foo" "agent workspace")
    (mk src "zig-out/bin/tern" "built")
    (mk src "local/secret" "top-level only")
    (fs/create-dirs (fs/path src "empty/inner"))
    (let [exe (mk src "run.sh" "#!/bin/sh")] (fs/set-posix-file-permissions exe "rwxr-xr-x"))
    (fs/create-sym-link (fs/path src "rel-link") "src/main.zig")
    (copy-tree! src dst #{})
    (let [r [["a checkout-dir VAR set in the environment is a dev override; unset or blank ones are not"
              (= {"SEGEL_DIR" "/live/segel"}
                 (do (mk d "modules/a.scm" "(define %checkout (checkout-dir \"TERN_DIR\" \"tern\"))")
                     (mk d "modules/b/c.scm" "(define x (checkout-dir \"SEGEL_DIR\"  \"segel\"))")
                     (dev-overrides (str d "/modules") {"SEGEL_DIR" "/live/segel" "TERN_DIR" "" "HOME" "/h"})))]
             ["the snapshot keeps sources, empty dirs, modes and relative links, and drops VCS state and build outputs"
              (and (= "x" (slurp (str dst "/src/main.zig")))
                   (fs/directory? (str dst "/empty/inner"))
                   (fs/executable? (str dst "/run.sh"))
                   (fs/exists? (str dst "/local/secret"))
                   (= "src/main.zig" (str (fs/read-link (str dst "/rel-link"))))
                   (not (fs/exists? (str dst "/.jj")))
                   (not (fs/exists? (str dst "/.jj-workspaces")))
                   (not (fs/exists? (str dst "/zig-out"))))]
             ["TOP-SKIP drops a top-level entry only"
              (let [d2 (str d "/snap2")] (copy-tree! src d2 #{"local" "main.zig"})
                (and (not (fs/exists? (str d2 "/local"))) (fs/exists? (str d2 "/src/main.zig"))))]
             ["a build that is the running system and the newest generation needs no activation"
              (and (not (activate? "/gnu/store/a-system" "/gnu/store/a-system" "/gnu/store/a-system"))
                   (activate? "/gnu/store/b-system" "/gnu/store/a-system" "/gnu/store/a-system")
                   (activate? "/gnu/store/a-system" "/gnu/store/a-system" "/gnu/store/b-system")
                   (activate? "/gnu/store/a-system" nil nil))]]]
      (fs/delete-tree d)
      r)))

(def long-steps #{"build" "reconfigure" "home-build" "home-check" "home-reconfigure" "stow" "refresh" "survive"})

(defn run-switch
  [mode force? planned & [on-build]]
  (let [log (atom []) running "/gnu/store/r-system" home-built "/gnu/store/h-home"
        cmd! (fn [argv] (swap! log conj [:cmd (vec argv)]))
        on-build (or on-build (fn [_]))]
    (with-redefs [user/mode mode
                  user/force? force?
                  with-switch-lock (fn [f] (f))
                  span/step! (fn [_ name] (swap! log conj [:step name]))
                  span/record! (fn [& _])
                  sh! (fn [_ & argv] (cmd! argv))
                  out! (fn [_ & argv]
                         (cmd! argv)
                         (cond (some #(str/ends-with? (str %) "/plan.scm") argv)
                               "compiling...\nsystem /gnu/store/x-system.drv\nactivate /gnu/store/x-activate.drv"
                               (some #{"/gnu/store/x-system.drv"} argv) (do (on-build :system) (str planned "\n/gnu/store/x-activate"))
                               :else (do (on-build :home) home-built)))
                  drv-output (fn [drv] (if (str/includes? drv "activate") "/gnu/store/x-activate" planned))
                  real (fn [p] (if (str/includes? p "guix-home") (if (= planned running) home-built "/gnu/store/o-home") running))
                  keep-sudo! (fn [] (cmd! ["keep-alive"]) (fn []))
                  channels-current! (fn [])
                  pins! (fn [] {:lagging 0})
                  snapshot! (fn [_] {:repo "/snap/repo" :env {}})
                  record-verified! (fn [& _])
                  sources! (fn [& _] {:checked 0})
                  refresh! (fn [])
                  survivors/snapshot (fn [& _] [])
                  survivors/await-problems (fn [& _] [])
                  survivors/report! (fn [& _] true)]
      (reset! sudo-stop nil)
      (binding [*out* (java.io.StringWriter.) *err* (java.io.StringWriter.)]
        (main))
      @log)))

(defn sudo? [[k argv]] (and (= :cmd k) (= "sudo" (first argv))))
(defn prompting? [[_ argv :as e]] (and (sudo? e) (not= "-n" (second argv))))

(defn prompts-only-before-long-steps? [log]
  (let [[before after] (split-with #(not (and (= :step (first %)) (long-steps (second %)))) log)]
    (and (<= (count (filter prompting? before)) 1)
         (not-any? prompting? after))))

(def sudo-results
  (let [no-op (run-switch :both false "/gnu/store/r-system")
        changed (run-switch :both false "/gnu/store/n-system")
        forced (run-switch :system true "/gnu/store/r-system")
        home-only (run-switch :home false "/gnu/store/n-system")
        source (slurp (str (fs/parent (fs/real-path *file*)) "/switch.bb"))]
    [["a changed system asks sudo -v once, before the build, then keeps it alive"
      (and (= 1 (count (filter prompting? changed)))
           (prompts-only-before-long-steps? changed)
           (some #{[:cmd ["keep-alive"]]} changed)
           (< (.indexOf changed [:cmd ["sudo" "-v"]]) (.indexOf changed [:step "build"])))]
     ["after the prompt, every sudo runs with -n, so none can ask again"
      (let [later (filter sudo? (drop-while #(not= % [:step "reconfigure"]) changed))]
        (and (seq later) (not-any? prompting? later)))]
     ["FORCE=1 asks up front too" (and (= 1 (count (filter prompting? forced))) (prompts-only-before-long-steps? forced))]
     ["a no-op switch runs no sudo" (not-any? sudo? no-op)]
     ["make home runs no sudo" (not-any? sudo? home-only)]
     ["an activation refreshes the font cache as the user, after reconfigure; a no-op does not"
      (let [fc [:cmd ["/run/current-system/profile/bin/fc-cache" "-f"]]]
        (and (< (.indexOf changed [:step "reconfigure"]) (.indexOf changed fc))
             (not-any? #{fc} no-op)))]
     ["the system evaluates once: the activate program plan.scm made, built beside it, runs as root; no guix reconfigure"
      (and (some #{[:cmd ["sudo" "-n" "/gnu/store/x-activate"]]} changed)
           (some #(= [:cmd ["guix" "build" "/gnu/store/x-system.drv" "/gnu/store/x-activate.drv"]]
                     [(first %) (into ["guix"] (rest (second %)))]) changed)
           (not-any? (fn [[k argv]] (and (= :cmd k) (some #{"reconfigure"} argv))) (concat changed home-only)))]
     ["a no-op builds only the system, not its activate program"
      (not-any? (fn [[k argv]] (and (= :cmd k) (some #{"/gnu/store/x-activate.drv"} argv))) no-op)]
     ["Home activates the built Home as the user, with activate-home.scm"
      (some (fn [[k argv]] (and (= :cmd k) (some #(str/ends-with? (str %) "/activate-home.scm") argv)
                                (= "/gnu/store/h-home" (last argv)) (not= "sudo" (first argv))))
            home-only)]
     ["switch.bb has one sudo that may prompt, sudo -v"
      (= ["\"sudo\" \"-v\""] (remove #(str/includes? % "-n") (re-seq #"\"sudo\"\s+[^\s)]+" source)))]]))

(def parallel-results
  (let [started {:system (promise) :home (promise)}
        overlapped (atom #{})
        log (run-switch :both false "/gnu/store/n-system"
                        (fn [side]
                          (deliver (started side) true)
                          (when (deref (started ({:system :home :home :system} side)) 5000 false)
                            (swap! overlapped conj side))))
        at #(.indexOf log [:step %])]
    [["the system and Home builds run at the same time" (= #{:system :home} @overlapped)]
     ["the system reconfigures, then Home activates, both after both builds"
      (< (max (at "build") (at "home-build") (at "home-check")) (at "reconfigure") (at "stow"))]]))

(def sources-results
  (let [status {"https://a/ok" 200 "https://a/gone" 404 "https://a/slow" :error "https://a/old" 410}
        log (run-switch :both false "/gnu/store/n-system")
        at #(.indexOf log [:step %])]
    [["only 404 and 410 count as gone, with the origin's name, and cached store items are skipped"
      (= [["b" "https://a/gone" 404] ["d" "https://a/old" 410]]
         (missing-sources ["a\thttps://a/ok\tuncached" "b\thttps://a/gone\tuncached"
                           "c\thttps://a/slow\tuncached" "d\thttps://a/old"
                           "e\thttps://a/gone\tcached" ""] status))]
     ["the sources step runs before either build"
      (< -1 (at "sources") (min (at "build") (at "home-build")))]]))

(def pin-sync-results
  (let [d (str (fs/create-temp-dir {:prefix "switch-pins-test"}))
        g (str d "/guix")
        jj! (fn [& args]
              (let [{:keys [exit out err]} @(apply p/process {:dir g :out :string :err :string} "jj" "--no-pager" args)]
                (when-not (zero? exit) (throw (ex-info err {})))
                (str/trim out)))
        a (apply str (repeat 40 "a"))
        b (apply str (repeat 40 "b"))
        c (apply str (repeat 40 "c"))
        d1 (apply str (repeat 40 "d"))
        h1 (apply str (repeat 52 "0"))
        h2 (apply str (repeat 52 "1"))]
    (fs/create-dirs g)
    (jj! "git" "init" "--colocate")
    (mk g "checkouts.lock" (checkouts/render [{:name "segel" :commit a :sha256 h1}
                                              {:name "tern" :commit c :sha256 h1}]))
    (jj! "commit" "-m" "base")
    (jj! "bookmark" "set" "master" "-r" "@-")
    (let [skipped (sync-built-pins! g (fn [] nil) (constantly true) {:skip? true})
          offline (sync-built-pins! g (fn [] nil) (constantly true))
          batched (sync-built-pins! g
                                    (fn [] [{:name "segel" :commit b :sha256 h2}
                                            {:name "tern" :commit d1 :sha256 h2}])
                                    (constantly true))
          lock-after (checkouts/read-lock g)
          r [["SKIP_PIN_SYNC skips fetching built pins" (= :skipped (:status skipped))]
             ["unreachable builder skips gracefully without failing switch" (= :unreachable (:status offline))]
             ["sync-built-pins! batches all newer green pins into one jj commit on master"
              (and (= :landed (:status batched))
                   (str/includes? (:message batched) "segel")
                   (str/includes? (:message batched) "tern")
                   (= b (:commit (first lock-after)))
                   (= d1 (:commit (second lock-after))))]]]
      (fs/delete-tree d)
      r)))

(def all-results (concat results survive-results sudo-results parallel-results
                         sources-results pin-sync-results))
(doseq [[name ok?] all-results] (println (if ok? "ok  " "FAIL") name))
(System/exit (if (every? second all-results) 0 1))
