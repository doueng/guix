(ns brygga.names-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brygga.model :as m]
            [brygga.names :as names]
            [brygga.windows :as w]))

(def sid "session:01a20e5c-c401-75a8-871f-fd591d3058e1")
(def b1 "block:01a20e5c-c401-7768-959a-e5c052d06461")
(def b2 "block:01a20e5c-c401-7768-959a-e5c0aaaa0002")
(def b3 "block:01a20e5c-c401-7768-959a-e5c0bbbb0003")

(defn- window [id label block] {:window_id id :label label :focused_block_id block
                                  :layers [{:kind "tiled" :layout {:rect [0 0 1 1] :block_id block}}]})

(defn- rex-view [label windows] {:session_id sid :label label :revision 1 :active_window_id (:window_id (first windows)) :windows windows})

(defn- shown
  [view & {:keys [servers startup]}]
  (let [[mm outs] (m/set-view (m/new-model (or servers [{:label "local"}]) {:env {"HOME" "/home/u"} :startup startup})
                              0 (m/view-of view))]
    (reduce (fn [mm [_ _ _ {:keys [block_id method]} tag]]
              (first (m/rex-response mm tag {:ok (case method
                                                   "process" {:foreground {:name "fish" :argv0 "-fish" :pid 10 :cwd "/home/u"} :home "/home/u"}
                                                   "title" {:title "~" :owner {:pid 10 :name "fish"}}
                                                   "pwd" {})})))
            (-> mm (assoc :engine-up true) (assoc-in [:servers 0 :conn] :up))
            (filter #(= :proc (first (nth % 4 nil))) outs))))

(defn- event [mm block name payload]
  (first (m/rex-event mm 0 {:type "session_event"
                            :payload {:session_id sid :event {:type "block_event"
                                                              :payload {:block_id block :name name :payload payload}}}})))

(defn- runs [mm block prog cwd & [pid]]
  (event mm block "process_changed" {:foreground {:name prog :argv0 prog :pid (or pid 20) :cwd cwd}}))

(deftest a-tab-is-named-by-the-program-and-directory-of-its-pane
  (let [mm (shown (rex-view "main" [(window "window:1" "Window 6b79c2d1" b1) (window "window:2" "Window 0000aaaa" b2)]))]
    (is (= "1 ~" (w/window-title mm b1)) "fish at home is ~")
    (testing "cd, reported by OSC 7, renames it"
      (let [mm (event mm b1 "pwd_changed" {:pwd "file://box/home/u/guix" :owner {:pid 10 :name "fish"}})]
        (is (= "1 guix" (w/window-title mm b1)))
        (testing "and so does a program starting and ending"
          (let [mm (runs mm b1 "jjui" "/home/u/guix")]
            (is (= "1 jjui" (w/window-title mm b1)))
            (is (= "jjui ~/guix" (m/pane-title mm b1)) "the pane title has its program and directory")
            (is (= "1 guix" (w/window-title (runs mm b1 "fish" "/home/u/guix" 10) b1)))))))
    (is (= "2 emacs" (w/window-title (runs mm b2 ".emacs-31.1-real" "/home/u") b2)) "Guix's wrapper name is cut to emacs")))

(deftest a-name-the-user-gave-stays-until-cleared
  (let [mm (shown (rex-view "main" [(window "window:1" "notes" b1)]))
        mm (runs mm b1 "nvim" "/home/u")]
    (is (= "1 notes" (w/window-title mm b1)))
    (let [cleared (first (m/rex-response mm [:view 0] {:ok (assoc (rex-view "main" [(window "window:1" "" b1)]) :revision 2)}))]
      (is (= "1 nvim" (w/window-title cleared b1)) "a blank label names it again"))))

(deftest a-startup-tab-keeps-its-label-while-its-program-runs
  (let [startup [{:label "shell"} {:label "pi" :command ["pi"]}]
        mm (shown (rex-view "main" [(window "window:1" "shell" b1) (window "window:2" "pi" b2)]) :startup {:windows startup})
        mm (runs (runs mm b2 "bb" "/home/u/guix") b1 "fish" "/home/u/guix" 10)]
    (is (= "1 guix" (w/window-title mm b1)) "the shell tab names itself")
    (is (= "2 pi" (w/window-title mm b2)) "pi's tab, whatever its interpreter")
    (is (= "2 src" (w/window-title (runs mm b2 "fish" "/home/u/src" 10) b2)) "back at the shell, its directory")))

(deftest a-startup-tab-running-another-program-is-named-by-it
  (let [startup [{:label "shell"} {:label "varv" :command ["varv" "inbox"]} {:label "jjui" :command ["jjui"]}]
        mm (shown (rex-view "main" [(window "window:1" "shell" b1) (window "window:2" "jjui" b2)]) :startup {:windows startup})]
    (is (= "2 jjui" (w/window-title (runs mm b2 "jjui" "/home/u/guix") b2)) "jjui's tab while jjui runs")
    (is (= "2 varv" (w/window-title (event mm b2 "process_changed" {:foreground {:name "tern" :argv0 "varv" :pid 20 :cwd "/home/u/guix"}}) b2))
        "T523: varv run where jjui was is varv, not the startup label")))

(deftest a-chrome-pane-is-named-by-its-page
  (let [info {:fg {:name "bb" :argv0 "rex-chrome" :cwd "/home/u"} :title "Hacker News"}]
    (is (= "Hacker News" (names/pane-name info "/home/u")) "the tab, as T240's rex-chrome titles it")
    (is (= "Chrome: Hacker News" (names/pane-title info "/home/u")) "the status line and title row")
    (is (= "Chrome" (names/pane-name (assoc info :title "") "/home/u")) "before the page has a title")
    (is (= "A very long pag…" (names/pane-name (assoc info :title "A very long page title") "/home/u")))))

(deftest skal-is-named-by-its-directory
  (is (= "guix" (names/pane-name {:fg {:name "snabb" :argv0 "skal" :cwd "/home/u/guix"}} "/home/u"))))

(deftest ssh-is-named-by-its-host
  (let [mm (-> (shown (rex-view "main" [(window "window:1" "" b1)]))
               (runs b1 "ssh" "/home/u")
               (event b1 "title_changed" {:title "me@build-box: ~/src" :owner {:pid 20 :name "ssh"}}))]
    (is (= "1 build-box" (w/window-title mm b1)))))

(deftest no-rex-id-reaches-the-screen
  (let [mm (shown (rex-view "" [(window "window:1" "Window 6b79c2d1" b1) (window "window:2" "Window 0000aaaa" b2)]))
        mm (assoc-in mm [:servers 0 :sessions] [["session:other" "work"] [sid ""]])
        text (str/join "\n" [(m/session-label mm) (w/window-title mm b1) (w/window-title mm b2)])]
    (is (not (re-find #"[0-9a-f]{6}" text)) text)
    (is (= "session 2" (m/session-label mm)) "an unlabelled session by its place")
    (testing "even before Rex told what runs in a pane"
      (let [bare (first (m/set-view (m/new-model [{:label "local"}]) 0 (m/view-of (rex-view "x" [(window "window:1" "Window 6b79c2d1" b3)]))))]
        (is (not (re-find #"[0-9a-f]{6}" (str (w/window-title bare b3)))))))))

(deftest program-names-read-as-a-person-calls-them
  (is (= "fish" (names/program {:name "fish" :argv0 "-fish"})))
  (is (= "flatpak" (names/program {:name ".flatpak-real" :argv0 "/run/current-system/profile/bin/flatpak"})))
  (is (= "emacs" (names/program {:name "emacsclient" :argv0 "emacsclient"})))
  (is (= "/srv/a b" (names/path-of "file://h/srv/a%20b")))
  (is (= "…/b/c" (names/short-dir "/home/u/a/b/c" "/home/u"))))
