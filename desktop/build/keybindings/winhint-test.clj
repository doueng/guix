(ns winhint-test
  (:require [clojure.test :refer [deftest is run-tests]]))
(load-file "desktop/bin/winhint")

(deftest labels-are-prefix-free
  (is (= ["a" "s" "d"] (winhint/labels 3)))
  (let [many (winhint/labels 30)]
    (is (= 30 (count (distinct many))))
    (is (every? #(= 2 (count %)) many))))

(def monitor {:x 0 :y 0 :activeWorkspace {:id 2} :specialWorkspace {:id 0}})

(defn win [address ws & {:as more}]
  (merge {:address address :class "c" :mapped true :hidden false :fullscreen 0
          :workspace {:id ws} :at [0 0] :size [10 10]} more))

(deftest only-the-shown-workspace-and-its-fullscreen-window
  (is (= [[[:wm "a"]] [[:wm "b"]]]
         (map :path (winhint/visible-windows monitor [(win "a" 2) (win "b" 2) (win "c" 3)]))))
  (is (= [[[:wm "b"]]]
         (map :path (winhint/visible-windows monitor [(win "a" 2) (win "b" 2 :fullscreen 1)])))))

(deftest a-group-shows-the-member-focused-last
  (let [g ["a" "b" "c"]
        clients [(win "a" 2 :grouped g :focusHistoryID 3) (win "b" 2 :grouped g :focusHistoryID 1)
                 (win "c" 2 :grouped g :focusHistoryID 4) (win "d" 2 :focusHistoryID 0)]]
    (is (= #{"a" "c"} (winhint/group-tabs clients)))
    (is (= [[[:wm "b"]] [[:wm "d"]]] (map :path (winhint/visible-windows monitor clients))))))

(def panes
  [{:pane "block:1" :session "s:1" :session_label "main" :tab "t:1" :tab_index 1 :tab_label "shell" :label "shell" :fg "fish"}
   {:pane "block:2" :session "s:1" :session_label "main" :tab "t:2" :tab_index 2 :tab_label "pi" :label "pi" :fg "tern"}
   {:pane "block:3" :session "s:1" :session_label "main" :tab "t:2" :tab_index 2 :tab_label "pi" :label "" :fg "jjui"}
   {:pane "block:4" :session "s:2" :session_label "site" :tab "t:3" :tab_index 1 :tab_label "bbh" :label "bbh" :fg "bash"}])

(deftest rex-panes-off-screen-are-listed-by-place
  (is (= [{:app "Rex" :title "main › 2 guix › pi" :path [[:wm "w"] [:rex "block:2" "s:1"]]}
          {:app "Rex" :title "main › 2 guix › jjui" :path [[:wm "w"] [:rex "block:3" "s:1"]]}
          {:app "Rex" :title "site › 1 bbh" :path [[:wm "w"] [:rex "block:4" "s:2"]]}]
         (winhint/rex-targets panes #{"block:1"} "w" {"t:2" "2 guix"})))
  (is (empty? (winhint/rex-targets panes #{} nil {})) "no Rex window, no way in"))

(deftest a-tern-offers-its-windows-hidden-files-views-and-bbh-workers
  (let [home (System/getProperty "user.home")
        outer [[:wm "w"] [:rex "block:2" "s:1"]]
        listing {:windows [{:index 0 :name (str home "/a.clj") :current true} {:index 2 :name "*bbh Router*" :current false}]
                 :buffers [{:handle 1 :name (str home "/a.clj") :path (str home "/a.clj") :shown true}
                           {:handle 4 :name "/tmp/b.txt" :path "/tmp/b.txt" :shown false}
                           {:handle 5 :name "*scratch*" :shown false}]
                 :views [{:module :bbh :id "router" :title "Router"}]}
        ts (winhint/tern-targets {:control 77} listing [{:id "T9" :title "Fix it"}] outer)]
    (is (= [["Tern" "window 1: ~/a.clj (current)"] ["Tern" "window 3: *bbh Router*"] ["Tern" "/tmp/b.txt"]
            ["bbh" "Router"] ["bbh" "Worker T9 Fix it"]]
           (map (juxt :app :title) ts)))
    (is (= (conj outer [:tern 77 {:op :view :module :bbh :id "worker T9"}]) (:path (last ts))))
    (is (= (conj outer [:tern 77 {:op :buffer :handle 4}]) (:path (nth ts 2))))
    (is (not-any? #(= "bbh" (:app %)) (winhint/tern-targets {:control 77} (assoc listing :views []) [{:id "T9" :title "x"}] outer))
        "Workers only from the Tern that shows bbh")))

(deftest a-process-finds-its-window-through-its-parents
  (let [me (.pid (java.lang.ProcessHandle/current))]
    (is (= "w" (winhint/window-of-pid [{:window "w" :pid (winhint/ppid me)}] me)))
    (is (nil? (winhint/window-of-pid [{:window "w" :pid -5}] me)))))

(deftest pick-matches-listed-targets-only
  (let [ts [{:label "a" :x 0 :path [[:wm "x"]]} {:label "s" :app "bbh" :title "Router"} {:label "d" :app "Tern" :title "/tmp/b.txt"}]]
    (is (= "s" (:label (winhint/matching ts "bbh Router"))))
    (is (= "d" (:label (winhint/matching ts "b.txt"))))))

(let [{:keys [fail error]} (run-tests 'winhint-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
