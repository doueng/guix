(ns brygga.tabbar-e2e
  "snabb verify:tabbar (T365): no tab's title draws past its tab. A throwaway
  Rex server (rexmux.testserver, its own HOME and socket, never yours) holds
  a session whose tabs are shell, a title far longer than a tab with ● and ·,
  one of wide CJK and combining characters, and next. The client, `bb attach`
  with brygga-render built from this checkout (or BRYGGA_RENDER), runs in a
  pane of a second session there, so Rex's own terminal parses what it draws,
  and `rex capture` reads the tab bar back. It must be exactly the tabs side
  by side, each long one cut to brygga.screen/max-tab cells with an ellipsis,
  every neighbour's label whole where bb placed it, and the last one cut at
  the terminal's edge, all in its 80 cells. No display."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [brygga.cells :as cells]
            [brygga.screen :as screen]
            [rexmux.testserver :as ts]))

(def here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))

(def tabs
  "The tabs after shell: a wide title, a short one, and a long one that the
  terminal's edge cuts, which is active (made last)."
  [(apply str "漢字のタイトル e\u0301 ● " (repeat 6 "漢字のタイトル "))
   "next"
   (apply str "jj ● guix  24 off-trunk · @ +87440 -0 · 7 extra ws" (repeat 6 " · more"))])

(defn- build!
  "brygga-render compiled from this checkout into DIR; its path."
  [dir]
  (let [repo (str (fs/canonicalize (fs/path here ".." ".." "..")))
        out (str dir "/brygga-render")]
    (p/shell {:dir repo} "guix" "shell" "-L" "modules" "gcc-toolchain"
             "-e" "(@ (engstrand packages ghostty) libghostty-vt)" "--"
             "gcc" "-O2" "-o" out (str here "/csrc/brygga-render.c") "-lghostty-vt" "-lpthread")
    out))

(defn- rj [s & args]
  (let [{:keys [exit out err]} (apply ts/rex! s args)]
    (if (zero? exit) (json/parse-string out true) (throw (ex-info (str "rex " (first args) ": " err) {})))))

(defn- attach-script!
  "A script that runs the client on session SID with RENDER."
  [s sid render]
  (let [root (:root s)
        f (str root "/attach.sh")
        env (merge (ts/env s) {"BRYGGA_CONFIG" (str root "/brygga.edn") "BRYGGA_RENDER" render
                               "BRYGGA_LOG" (str root "/client.log")})]
    (spit (str root "/brygga.edn") (pr-str {:startup {:label "main" :cwd root :windows [{:label "shell"}]}}))
    (spit f (str "#!/bin/sh\n" (str/join "\n" (for [[k v] env] (str "export " k "='" v "'")))
                 "\ncd '" here "' && exec '" (fs/which "snabb") "' attach --session " sid " 2>>'" root "/client.err'\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    f))

(defn expected-bar
  "The tab bar's text for tabs NAMES (the active one last) in W cells: each
  name cut to max-tab cells, and what passes the edge cut there."
  [session names w]
  (let [n (count names)
        txts (map-indexed (fn [i nm]
                            (let [nm (cells/fit (str (inc i) " " nm) screen/max-tab)]
                              (if (= i (dec n)) (str " [" nm "]") (str "  " nm " "))))
                          names)]
    (loop [out (str " " session " │") [t & more] txts]
      (let [room (- w (cells/cells out))]
        (if (or (nil? t) (<= room 0)) out (recur (str out (cells/fit t room)) more))))))

(defn -main [& _]
  (let [dir (str (fs/create-temp-dir {:prefix "brygga-tabbar-"}))
        render (or (System/getenv "BRYGGA_RENDER") (build! dir))
        s (ts/start!)
        failures (atom 0)
        check! (fn [what ok detail]
                 (println (if ok "PASS" "FAIL") (str "tabbar: " what) (if ok "" (str "- " (pr-str detail))))
                 (when-not ok (swap! failures inc)))]
    (try
      (let [sid (:session_id (rj s "new" "main" "--window" "shell" "--json"))]
        (doseq [l tabs]
          (rj s "api" "call" "-s" sid "session.new_window"
              (json/generate-string {:session_id sid :window_label l
                                     :layout {:block {:flavor "com.superlogical.terminal.shell" :label l
                                                      :options {:cwd (:root s)}}}})))
        (let [viewer (rj s "new" "viewer" "--shell" "none" "--json" "--" (attach-script! s sid render))
              block (-> viewer :initial_windows first :block_ids first)
              ;; The shell tab is named by its directory, the test HOME: ~.
              want (expected-bar "main" (into ["~"] tabs) 80)
              bar (fn [] (first (str/split-lines (str (:out (ts/rex! s "capture" "-b" block "--format" "text"))))))
              end (+ (System/currentTimeMillis) 20000)
              row (loop [] (let [r (bar)]
                             (if (or (some-> r (str/starts-with? want)) (> (System/currentTimeMillis) end))
                               r
                               (do (Thread/sleep 200) (recur)))))
              width (cells/cells row)]
          (println "bar:" (pr-str row))
          (check! "the bar is the tabs side by side, each where bb placed it" (some-> row (str/starts-with? want)) {:want want :got row})
          (check! "the wide title ends in an ellipsis within max-tab cells"
                  (str/includes? row (str "  " (cells/fit (str "2 " (first tabs)) screen/max-tab) "   3 next "))
                  row)
          (check! "its neighbours' labels are whole" (and (str/includes? row "  1 ~   2 漢字") (str/includes? row "  3 next  [4 jj ● guix")) row)
          (check! "the last tab is cut at the edge with an ellipsis" (str/ends-with? row "…") row)
          (check! "the bar fills the terminal's 80 cells, no more" (= 80 width) width)))
      (finally
        (ts/stop! s)
        (fs/delete-tree dir)))
    (System/exit (if (zero? @failures) 0 1))))
