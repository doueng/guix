#!/usr/bin/env snabb
;; rexdrive's own checks, on a throwaway Rex server: each step passes when
;; its state holds and fails when it does not, keys reach the program
;; as Rex encodes them, goldens are waits, scenarios run in parallel, and
;; events! sees a tab shown for no time at all.
;;   bb desktop/build/rexdrive/test.bb
(require '[babashka.classpath :as cp]
         '[babashka.fs :as fs]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(cp/add-classpath (str (fs/path (fs/parent (fs/absolutize *file*)) "src")))
(require '[rexdrive :as rd])

(def fails (atom 0))
(defn check [what ok & [detail]]
  (when-not ok (swap! fails inc))
  (println (if ok "ok  " "FAIL") what (if (and detail (not ok)) (pr-str detail) "")))

(def tmp (str (fs/create-temp-dir {:prefix "rexdrive-test-"})))
(def bash {:cmd ["bash" "--norc" "--noprofile"] :env {"PS1" "$ "} :size [80 12] :timeout 1})
(defn sc [n steps & {:as more}] (merge bash {:name n :steps (into [[:raw]] steps)} more))
(spit (str tmp "/f.txt") "hello\n")
(fs/create-dirs (str tmp "/golden"))
(spit (str tmp "/golden/g.prompt.txt") (str "$\n" (str/join (repeat 11 "\n")) "-- cursor 1,3\n"))
(spit (str tmp "/golden/bad.prompt.txt") "not this screen\n")

(def cases
  ;; [scenario should-pass?]
  [[(sc "screen" [[:type "echo hi-there"] [:key "enter"] [:screen "\nhi-there"]]) true]
   [(sc "screen-miss" [[:screen "never printed"]]) false]
   [(sc "screen-re" [[:type "echo n=42"] [:key "enter"] [:screen-re "\nn=%d+"]]) true]
   [(sc "no-screen-hit" [[:type "echo oops"] [:key "enter"] [:screen "\noops"] [:no-screen "oops"]]) false]
   [(sc "fg" [[:type "sleep 5"] [:key "enter"] [:fg "sleep"] [:key "ctrl+c"] [:fg "bash"]]) true]
   [(sc "fg-miss" [[:fg "sleep"]]) false]
   [(sc "exit" [[:type "exit 3"] [:key "enter"] [:exit 3]]) true]
   [(sc "exit-wrong" [[:type "exit 3"] [:key "enter"] [:exit 0]]) false]
   [(sc "file" [[:file (str tmp "/f.txt") "hello\n"]]) true]
   [(sc "file-wrong" [[:file (str tmp "/f.txt") "bye\n"]]) false]
   [(sc "g" [[:expect "prompt"]] :golden (str tmp "/golden")) true]
   [(sc "bad" [[:expect "prompt"]] :golden (str tmp "/golden")) false]
   [(sc "closed" [[:type "exit"] [:key "enter"] [:closed]] :close-on-exit true) true]
   [(sc "closed-miss" [[:closed]] :close-on-exit true) false]
   ;; Keys as Rex encodes them, read back by cat -v.
   [(sc "keys" [[:type "cat -v"] [:key "enter"] [:fg "cat"]
                 [:key "alt+x"] [:key "up"] [:key "ctrl+a"] [:key "enter"]
                 [:screen "\n^[x^[[A^A\n"] [:key "ctrl+d"] [:fg "bash"]]) true]])

(def srv (rd/server!))
(try
  (let [t0 (System/nanoTime)
        results (rd/run-all! srv (map first cases) :parallel 8)
        ms (quot (- (System/nanoTime) t0) 1000000)]
    (doseq [[[s want] r] (map vector cases results)]
      (check (str (:name s) (if want " passes" " fails")) (= want (boolean (:ok r)))
             (or (:error r) (some #(when-not (:ok %) (select-keys % [:step :detail])) (:steps r)))))
    (check "a golden wait leaves the screen it matched" (= (slurp (str tmp "/golden/g.prompt.txt"))
                                                         (get-in (nth results 10) [:snaps :prompt])))
    (println (str "  " (count cases) " scenarios, 8 at a time: " ms " ms")))
  ;; events! sees a tab that is active for no time at all.
  (let [made (json/parse-string (:out (rd/rex! srv "new" "tabs" "--json" "--" "sleep" "60")) true)
        sid (:session_id made)
        _ (rd/rex! srv "window" "new" "-s" sid "--" "sleep" "60")
        wins (mapv :window_id (:windows (json/parse-string (:out (rd/rex! srv "api" "call" "session.view" (json/generate-string {:session_id sid}))) true)))
        {:keys [events stop!]} (rd/events! srv sid)]
    (rd/rex! srv "do" "-s" sid "-e" (str "rex.session.focus_window{window_id='" (wins 0) "'} "
                                       "rex.session.focus_window{window_id='" (wins 1) "'}"))
    (let [seen (loop [n 0] (let [a (rd/active-windows @events)]
                             (if (or (= 2 (count a)) (> n 100)) a (do (Thread/sleep 20) (recur (inc n))))))]
      (stop!)
      (check "events! records a tab shown for no time" (= wins seen) seen)))
  (finally (rd/stop! srv) (fs/delete-tree tmp)))

(println (if (zero? @fails) "rexdrive: all passed" (str "rexdrive: " @fails " failed")))
(System/exit (if (zero? @fails) 0 1))
