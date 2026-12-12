#!/usr/bin/env snabb
;; make switch's snapshot and skip rule (desktop/build/switch/switch.bb) on a
;; made-up repo and checkouts, survive's guard (desktop/lib/survivors.clj)
;; on a made-up /proc, and when sudo may ask; nothing here runs guix or sudo.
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
    ;; Tern (T433): 17 is the person's editor; varv's Inbox (20), its pair
    ;; pane (21) and a test's Tern on a throwaway config (22) hold no work.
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
        src (str d "/editor") other (str d "/snabb") dst (str d "/snap/editor")]
    (mk src "src/main.zig" "x")
    (mk src ".jj/repo/store" "vcs")
    (mk src "zig-out/bin/tern" "built")
    (mk src "local/secret" "top-level only")
    (fs/create-dirs (fs/path src "empty/inner"))
    (let [exe (mk src "run.sh" "#!/bin/sh")] (fs/set-posix-file-permissions exe "rwxr-xr-x"))
    (mk other "build.zig" "y")
    (fs/create-dirs (fs/path src "deps"))
    (fs/create-sym-link (fs/path src "deps/snabb") other)
    (fs/create-sym-link (fs/path src "rel-link") "src/main.zig")
    (copy-tree! src dst #{})
    (retarget-links! dst [[src dst] [other (str d "/snap/snabb")]])
    (let [r [["checkout-dir calls in the modules name the checkouts to snapshot"
              (= [["SNABB_DIR" "snabb"] ["TERN_DIR" "tern"]]
                 (do (mk d "modules/a.scm" "(define %checkout (checkout-dir \"TERN_DIR\" \"tern\"))")
                     (mk d "modules/b/c.scm" "(define x (checkout-dir \"SNABB_DIR\"  \"snabb\"))")
                     (checkouts (str d "/modules"))))]
             ["the snapshot keeps sources, empty dirs and modes, and drops VCS state and build outputs"
              (and (= "x" (slurp (str dst "/src/main.zig")))
                   (fs/directory? (str dst "/empty/inner"))
                   (fs/executable? (str dst "/run.sh"))
                   (fs/exists? (str dst "/local/secret"))
                   (not (fs/exists? (str dst "/.jj")))
                   (not (fs/exists? (str dst "/zig-out"))))]
             ["TOP-SKIP drops a top-level entry only"
              (let [d2 (str d "/snap2")] (copy-tree! src d2 #{"local" "main.zig"})
                (and (not (fs/exists? (str d2 "/local"))) (fs/exists? (str d2 "/src/main.zig"))))]
             ["an absolute link into another snapshotted checkout points at its snapshot; a relative one stays"
              (and (= (str d "/snap/snabb") (str (fs/read-link (str dst "/deps/snabb"))))
                   (= "src/main.zig" (str (fs/read-link (str dst "/rel-link")))))]
             ["a build that is the running system and the newest generation needs no activation"
              (and (not (activate? "/gnu/store/a-system" "/gnu/store/a-system" "/gnu/store/a-system"))
                   (activate? "/gnu/store/b-system" "/gnu/store/a-system" "/gnu/store/a-system")
                   ;; rolled back: running a but the newest generation is b
                   (activate? "/gnu/store/a-system" "/gnu/store/a-system" "/gnu/store/b-system")
                   (activate? "/gnu/store/a-system" nil nil))]]]
      (fs/delete-tree d)
      r)))

(defn jj! [dir & args]
  (let [{:keys [exit err]} @(apply p/process {:dir dir :out :string :err :string} "jj" args)]
    (when-not (zero? exit) (throw (ex-info (str "jj " (str/join " " args) ": " err) {})))))

(def committed-results
  (let [d (str (fs/create-temp-dir {:prefix "switch-committed"}))
        src (str d "/snabb") dst (str d "/snap") dst2 (str d "/snap2")]
    (fs/create-dirs src)
    (jj! src "git" "init" "--colocate")
    (mk src "keep.txt" "k") (mk src "mod.txt" "old") (mk src "gone.txt" "g") (mk src "cache" "tracked")
    (fs/set-posix-file-permissions (mk src "run.sh" "#!/bin/sh") "rwxr-xr-x")
    (fs/create-sym-link (fs/path src "link") "keep.txt")
    (jj! src "commit" "-m" "base")
    ;; Unfinished work in the working copy, undescribed:
    (mk src "mod.txt" "new") (mk src "sub/dir/new.zig" "wip") (fs/delete (fs/path src "gone.txt"))
    (fs/set-posix-file-permissions (str src "/run.sh") "rw-r--r--")
    (fs/delete (fs/path src "link")) (fs/create-sym-link (fs/path src "link") "mod.txt")
    ;; A once-tracked path now ignored, with an ignored directory in its place (editor's deps):
    (fs/delete (fs/path src "cache")) (mk src ".gitignore" "cache/\n") (mk src "cache/x" "ignored")
    (copy-tree! src dst #{})
    (let [undescribed (keep-committed! src dst)
          _ (jj! src "describe" "-m" "ship me")
          _ (copy-tree! src dst2 #{})
          described (keep-committed! src dst2)
          r [["an undescribed working copy is left out: changed, added, deleted, re-moded and re-linked paths are as committed"
              (and (= 6 (:left-out undescribed))
                   (= "old" (slurp (str dst "/mod.txt"))) (= "k" (slurp (str dst "/keep.txt")))
                   (= "g" (slurp (str dst "/gone.txt")))
                   (not (fs/exists? (str dst "/sub")))
                   (fs/executable? (str dst "/run.sh"))
                   (= "keep.txt" (str (fs/read-link (str dst "/link"))))
                   (not (fs/exists? (str dst "/.gitignore"))))]
             ["an ignored file standing where a tracked one was stays"
              (= "ignored" (slurp (str dst "/cache/x")))]
             ["a described working copy is the committed one and ships as it is"
              (and (= 0 (:left-out described)) (= "new" (slurp (str dst2 "/mod.txt")))
                   (fs/exists? (str dst2 "/sub/dir/new.zig")) (not (fs/exists? (str dst2 "/gone.txt"))))]
             ["a directory that is not a jj checkout is copied as it is"
              (nil? (keep-committed! (str d "/snap") (str d "/snap")))]]]
      (fs/delete-tree d)
      r)))

;; T415: a Worker landed on main from a workspace of its own, so the user's
;; checkout still sat on the old main with an empty change; switch built that.
(def lagging-results
  (let [d (str (fs/create-temp-dir {:prefix "switch-lagging"}))
        src (str d "/segel") ws (str d "/worker") snap #(str d "/snap" %)
        ship! (fn [n] (copy-tree! src (snap n) #{}) [(keep-committed! src (snap n)) (slurp (str (snap n) "/layout.clj"))])]
    (fs/create-dirs src)
    (jj! src "git" "init" "--colocate")
    (mk src "layout.clj" "hsplit")
    (jj! src "commit" "-m" "old")
    (jj! src "bookmark" "set" "main" "-r" "@-")
    (jj! src "workspace" "add" "--name" "worker" "-r" "main" ws)
    (mk ws "layout.clj" "vsplit below")
    (jj! ws "commit" "-m" "below")
    (jj! ws "bookmark" "set" "main" "-r" "@-")
    (let [[lag lag-file] (ship! 1)
          ;; The user's own committed work on the old commit stays as it is.
          _ (mk src "layout.clj" "mine")
          _ (jj! src "describe" "-m" "mine")
          [own own-file] (ship! 2)
          _ (jj! src "new" "main")
          [cur cur-file] (ship! 3)
          r [["a checkout that only lags main builds main, and says what it replaced"
              (and (= "vsplit below" lag-file) (:behind lag) (= 0 (:left-out lag)))]
             ["a checkout with described work on an old main builds that work"
              (and (= "mine" own-file) (nil? (:behind own)))]
             ["a checkout on main builds main, with nothing replaced"
              (and (= "vsplit below" cur-file) (nil? (:behind cur)) (= 0 (:left-out cur)))]]]
      (fs/delete-tree d)
      r)))

;; sudo (T331): the run below is switch itself with every command recorded
;; instead of run. The only sudo that may prompt is sudo -v, and it must come
;; before the first long step; a no-op or Home-only run must not run sudo.
(def long-steps #{"build" "reconfigure" "home-build" "home-check" "home-reconfigure" "stow" "refresh" "survive"})

(defn run-switch
  "Events of a recorded switch in MODE: [:step name] and [:cmd argv].
  ON-BUILD, if given, runs inside each build with :system or :home."
  [mode force? planned & [on-build]]
  (let [log (atom []) running "/gnu/store/r-system" home-built "/gnu/store/h-home"
        cmd! (fn [argv] (swap! log conj [:cmd (vec argv)]))
        on-build (or on-build (fn [_]))]
    (with-redefs [user/mode mode
                  user/force? force?
                  span/step! (fn [_ name] (swap! log conj [:step name]))
                  span/record! (fn [& _])
                  sh! (fn [_ & argv] (cmd! argv))
                  out! (fn [_ & argv]
                         (cmd! argv)
                         (cond (some #{"-d"} argv) "/gnu/store/x-system.drv"
                               (= ["build" "/gnu/store/x-system.drv"] (take-last 2 argv)) (do (on-build :system) planned)
                               :else (do (on-build :home) home-built)))
                  drv-output (fn [_] planned)
                  real (fn [p] (if (str/includes? p "guix-home") home-built running))
                  keep-sudo! (fn [] (cmd! ["keep-alive"]) (fn []))
                  channels-current! (fn [])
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
     ["switch.bb has one sudo that may prompt, sudo -v"
      (= ["\"sudo\" \"-v\""] (remove #(str/includes? % "-n") (re-seq #"\"sudo\"\s+[^\s)]+" source)))]]))

;; T388: the system and Home build at once, so the builder's two slots
;; overlap them; both activate only after both are built, the system first.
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

;; T450: a url-fetch origin that is gone fails the switch before any build.
(def sources-results
  (let [status {"https://a/ok" 200 "https://a/gone" 404 "https://a/slow" :error "https://a/old" 410}
        log (run-switch :both false "/gnu/store/n-system")
        at #(.indexOf log [:step %])]
    [["only 404 and 410 count as gone, with the origin's name"
      (= [["b" "https://a/gone" 404] ["d" "https://a/old" 410]]
         (missing-sources ["a\thttps://a/ok" "b\thttps://a/gone" "c\thttps://a/slow" "d\thttps://a/old" ""] status))]
     ["the sources step runs before either build"
      (< -1 (at "sources") (min (at "build") (at "home-build")))]]))

(def all-results (concat results committed-results lagging-results survive-results sudo-results parallel-results
                         sources-results))
(doseq [[name ok?] all-results] (println (if ok? "ok  " "FAIL") name))
(System/exit (if (every? second all-results) 0 1))
