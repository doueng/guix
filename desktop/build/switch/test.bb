#!/usr/bin/env bb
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
        bbh ["bb" "--config" "/r/desktop/build/bbh/bb.edn" "-m" "bbh.main"]]
    (proc! d 10 (conj bbh "super" "serve") 100)
    (proc! d 11 (conj bbh "super" "host") 100)
    (proc! d 13 (conj bbh "acp" "--id" "router") 100)
    (proc! d 14 (conj bbh "acp" "--id" "super-W1") 100)
    (proc! d 15 ["/gnu/store/x-rex/bin/rex" "server" "run" "--listen" "unix:///run/user/1000/rex/server.sock"] 100)
    (proc! d 16 ["/gnu/store/x-rex/bin/rex" "server" "run" "--listen" "unix:///tmp/t/rex.sock" "--state-dir" "/tmp/t"] 100)
    (proc! d 17 ["bbh"] 100 "/gnu/store/x-tern/bin/tern")
    (proc! d 18 ["/gnu/store/x-keyway/bin/keyway" "run" "-c" "r.edn"] 100)
    (proc! d 19 ["claude" "--system-prompt" "bbh.main super serve; rex server run"] 100)
    (let [before (survivors/snapshot d)
          by-id (into {} (map (juxt :id :pid)) before)
          r [["survive finds bbh, the Router and Workers, the session's Rex, Tern and keyway, and no test server or prompt"
              (= {"bbh-super" 10 "bbh-host" 11 "router" 13 "acp:super-W1" 14
                  "rex-server" 15 "tern" 17 "keyway" 18}
                 by-id)]
             ["nothing lost, no problem" (empty? (survivors/problems before before))]
             ["a restarted Rex server, host or Tern, or a gone Worker, is a problem"
              (let [after (map #(cond-> % (#{"rex-server" "bbh-host" "tern"} (:id %)) (assoc :start "999")) before)
                    after (remove #(= "acp:super-W1" (:id %)) after)]
                (= 4 (count (survivors/problems before after))))]
             ["bbh-super, the Router and keyway may restart, but must run again"
              (let [after (map #(cond-> % (#{"bbh-super" "router" "keyway"} (:id %)) (assoc :pid 99 :start "999")) before)]
                (and (empty? (survivors/problems before after))
                     (= 1 (count (survivors/problems before (remove #(= "router" (:id %)) after))))))]]]
      (fs/delete-tree d)
      r)))

(def results
  (let [d (str (fs/create-temp-dir {:prefix "switch-test"}))
        src (str d "/editor") other (str d "/fastbb") dst (str d "/snap/editor")]
    (mk src "src/main.zig" "x")
    (mk src ".jj/repo/store" "vcs")
    (mk src "zig-out/bin/tern" "built")
    (mk src "local/secret" "top-level only")
    (fs/create-dirs (fs/path src "empty/inner"))
    (let [exe (mk src "run.sh" "#!/bin/sh")] (fs/set-posix-file-permissions exe "rwxr-xr-x"))
    (mk other "build.zig" "y")
    (fs/create-dirs (fs/path src "deps"))
    (fs/create-sym-link (fs/path src "deps/fastbb") other)
    (fs/create-sym-link (fs/path src "rel-link") "src/main.zig")
    (copy-tree! src dst #{})
    (retarget-links! dst [[src dst] [other (str d "/snap/fastbb")]])
    (let [r [["checkout-dir calls in the modules name the checkouts to snapshot"
              (= [["FASTBB_DIR" "fastbb"] ["TERN_DIR" "editor"]]
                 (do (mk d "modules/a.scm" "(define %checkout (checkout-dir \"TERN_DIR\" \"editor\"))")
                     (mk d "modules/b/c.scm" "(define x (checkout-dir \"FASTBB_DIR\"  \"fastbb\"))")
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
              (and (= (str d "/snap/fastbb") (str (fs/read-link (str dst "/deps/fastbb"))))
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
        src (str d "/fastbb") dst (str d "/snap") dst2 (str d "/snap2")]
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

;; sudo (T331): the run below is switch itself with every command recorded
;; instead of run. The only sudo that may prompt is sudo -v, and it must come
;; before the first long step; a no-op or Home-only run must not run sudo.
(def long-steps #{"build" "reconfigure" "home-build" "home-check" "home-reconfigure" "stow" "refresh" "survive"})

(defn run-switch
  "Events of a recorded switch in MODE: [:step name] and [:cmd argv]."
  [mode force? planned]
  (let [log (atom []) running "/gnu/store/r-system" home-built "/gnu/store/h-home"
        cmd! (fn [argv] (swap! log conj [:cmd (vec argv)]))]
    (with-redefs [user/mode mode
                  user/force? force?
                  span/step! (fn [_ name] (swap! log conj [:step name]))
                  span/record! (fn [& _])
                  sh! (fn [_ & argv] (cmd! argv))
                  out! (fn [_ & argv]
                         (cmd! argv)
                         (cond (some #{"-d"} argv) "/gnu/store/x-system.drv"
                               (= ["build" "/gnu/store/x-system.drv"] (take-last 2 argv)) planned
                               :else home-built))
                  drv-output (fn [_] planned)
                  real (fn [p] (if (str/includes? p "guix-home") home-built running))
                  keep-sudo! (fn [] (cmd! ["keep-alive"]) (fn []))
                  channels-current! (fn [])
                  snapshot! (fn [_] {:repo "/snap/repo" :env {}})
                  record-verified! (fn [& _])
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

(def all-results (concat results committed-results survive-results sudo-results))
(doseq [[name ok?] all-results] (println (if ok? "ok  " "FAIL") name))
(System/exit (if (every? second all-results) 0 1))
