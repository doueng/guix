#!/usr/bin/env bb
;; desktop/lib/dusk/session.clj: which Hyprland events reach kanata and the
;; which-key panel, and that the scripts it loads stay quiet as libraries.
(require '[babashka.classpath :as cp] '[babashka.fs :as fs] '[clojure.test :refer [deftest is run-tests]])
(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(cp/add-classpath (str root "/desktop/lib"))
(require '[dusk.session :as s] '[dusk.reload :as reload] '[clojure.string :as str])

(deftest events
  (is (= [[:focus "google-chrome"]] (s/effects "activewindow>>google-chrome,New Tab")))
  (is (= [[:focus ""]] (s/effects "activewindow>>,")) "no window: kanata goes to base")
  (is (= [[:submap "local-chrome-t"]] (s/effects "submap>>local-chrome-t")))
  (is (= [[:submap ""]] (s/effects "submap>>")) "leaving a submap hides the panel")
  (is (= [] (s/effects "workspace>>2")))
  (is (= [] (s/effects "activewindowv2>>55d0")) "the v2 event carries no class"))

(deftest scripts-load-as-libraries
  (doseq [n ["hyprkan" "keyleader" "palette"]]
    (is (= "" (with-out-str (s/load-script! n))) n))
  (is (fn? @(resolve 'hyprkan/focus!)))
  (is (fn? @(resolve 'palette/open!))))

(deftest submap-panel
  ;; This checkout's leader.edn, through keyleader's KEYLEADER_CONFIG.
  (let [shown (atom :none)]
    (s/apply-effect! #(reset! shown %) [:submap "local-chrome-t"])
    (is (= "Alt+Space t" (:title @shown)))
    (is (some #{["n" "New tab"]} (:rows @shown)))
    (s/apply-effect! #(reset! shown %) [:submap "reset"])
    (is (nil? @shown) "a submap that is not a leader menu hides the panel")))

(deftest sources-are-what-the-bb-loads
  ;; After the session loads its scripts, every repo namespace loaded is in
  ;; dusk.reload/sources, and sources hold nothing else: make status marks Dusk
  ;; stale for exactly these files (T245: desktop/lib/stale.clj never was one).
  (doseq [n ["hyprkan" "keyleader" "palette"]] (s/load-script! n))
  (let [globbed (set (for [g reload/sources f (fs/glob root g) :when (fs/regular-file? f)]
                       (str (fs/relativize root f))))
        loaded (set (for [n (map ns-name (all-ns))
                          base ["desktop/lib/" "desktop/build/rexmux/sidecar/"]
                          :let [f (str base (-> (str n) (str/replace "." "/") (str/replace "-" "_")) ".clj")]
                          :when (fs/exists? (fs/path root f))]
                      f))
        scripts (set (for [n ["hyprkan" "keyleader" "keyguide" "palette"] :when (find-ns (symbol n))] (str "desktop/bin/" n)))
        others (set (remove #(re-find #"^desktop/(build/dusk/runtime|configs/dusk)/|^desktop/lib/dusk/reload\.clj$" %) globbed))]
    (is (= #{} (clojure.set/difference loaded globbed)) "loaded but not in sources")
    (is (= #{} (clojure.set/difference others (into loaded scripts))) "in sources but never loaded")
    (is (not (globbed "desktop/lib/stale.clj")))))

(deftest plan
  (is (= {:restart ["desktop/build/dusk/runtime/dusk/runtime.clj"] :nss '[dusk.ui rexmux.registry dusk.session]
          :scripts ["desktop/bin/keyleader"] :config ["desktop/configs/dusk/config.clj"]}
         (reload/plan ["desktop/lib/dusk/session.clj" "desktop/bin/keyleader" "desktop/configs/dusk/config.clj"
                       "desktop/build/dusk/runtime/dusk/runtime.clj" "desktop/build/dusk/runtime/dusk/ui.clj"
                       "desktop/build/rexmux/sidecar/rexmux/registry.clj"])))
  (is (= '[hypr.dispatch keylog dusk.palette] (reload/order '[dusk.palette keylog hypr.dispatch] {'dusk.palette #{'keylog 'hypr.dispatch}}))))

(defn- fake-hyprland
  "A Unix socket at PATH that sends each line put on the returned queue to every
  client connected so far."
  [path]
  (let [server (java.nio.channels.ServerSocketChannel/open java.net.StandardProtocolFamily/UNIX)
        clients (atom [])
        q (java.util.concurrent.LinkedBlockingQueue.)]
    (.bind server (java.net.UnixDomainSocketAddress/of ^String path))
    (future (loop [] (swap! clients conj (.accept server)) (recur)))
    (future (loop []
              (let [line (.take q) bs (.getBytes (str line "\n"))]
                (doseq [c @clients] (try (.write c (java.nio.ByteBuffer/wrap bs)) (catch Exception _))))
              (recur)))
    {:q q :clients clients :server server}))

(s/load-script! "hyprkan")

(deftest follower-takes-over-without-a-gap
  (let [dir (fs/create-temp-dir) path (str dir "/socket2.sock")
        {:keys [q clients]} (fake-hyprland path)
        seen (atom [])
        threads (atom [])
        wait (fn [pred] (loop [n 0] (or (pred) (when (< n 100) (Thread/sleep 20) (recur (inc n))))))]
    (with-redefs [s/event-socket (fn [] path)
                  hyprkan/active-class (constantly "kt.term")
                  s/apply-effect! (fn [_ [kind arg]] (when (= kind :submap) (swap! seen conj [(.getName (Thread/currentThread)) arg])))]
      (let [a (#'s/follower-thread nil)]
        (reset! @#'s/follower a)
        (.start a)
        (wait #(= 1 (count @clients)))
        (.put q "submap>>one")
        (is (wait #(= 1 (count @seen))))
        (s/restart-follower!)
        ;; Events sent while the new follower connects still reach the old one, even
        ;; the ones sent after it connected but before the server added it.
        (doseq [i (range 20)] (.put q (str "submap>>e" i)) (Thread/sleep 5))
        (wait #(= 2 (count @clients)))
        ;; The first event the new one reads makes it current; at that one both may act.
        (.put q "submap>>warm")
        (wait #(some (fn [[_ arg]] (= "warm" arg)) @seen))
        (Thread/sleep 50)
        (.put q "submap>>last")
        (is (wait #(some (fn [[_ arg]] (= "last" arg)) @seen)))
        (Thread/sleep 100)
        (is (= (into ["one"] (concat (map #(str "e" %) (range 20)) ["warm" "last"])) (distinct (map second @seen)))
            "every event reached a follower")
        (is (not (.isAlive a)) "the old follower stopped")
        (is (.isAlive ^Thread @@#'s/follower) "the new one runs")
        (is (= 1 (count (filter (fn [[_ arg]] (= "last" arg)) @seen))) "after the takeover only the new one acts")))))

(deftest a-follower-from-before-t245-retires
  ;; The loop the running Dusk had before T245 (plain hypr-events, catching
  ;; Exception): reloading session.clj into it must stop it once the new one runs.
  (let [dir (fs/create-temp-dir) path (str dir "/socket2.sock")
        {:keys [q clients]} (fake-hyprland path)
        seen (atom [])
        wait (fn [pred] (loop [n 0] (or (pred) (when (< n 100) (Thread/sleep 20) (recur (inc n))))))]
    (with-redefs [s/event-socket (fn [] path)
                  hyprkan/active-class (constantly "kt.term")
                  s/apply-effect! (fn [_ [kind arg]] (when (= kind :submap) (swap! seen conj [(.getName (Thread/currentThread)) arg])))]
      (let [old (doto (Thread. ^Runnable
                               (fn []
                                 (loop []
                                   (try
                                     (with-open [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of ^String (#'s/event-socket)))
                                                 r (java.io.BufferedReader. (java.io.InputStreamReader. (java.nio.channels.Channels/newInputStream ch)))]
                                       (doseq [line (line-seq r) e (s/effects line)]
                                         (try (s/apply-effect! nil e) (catch Exception _))))
                                     (catch Exception _))
                                   (Thread/sleep 1000)
                                   (recur)))
                               "hypr-events")
                  (.setDaemon true))]
        (reset! @#'s/current 0)
        (reset! @#'s/follower old)
        (.start old)
        (wait #(= 1 (count @clients)))
        (s/restart-follower!)
        (wait #(= 2 (count @clients)))
        (.put q "submap>>a")
        (.put q "submap>>b")
        (is (wait #(not (.isAlive old))) "the old follower stopped")
        (is (wait #(some (fn [[n arg]] (and (not= "hypr-events" n) (= "b" arg))) @seen)) "the new one acts")
        (is (not-any? (fn [[n arg]] (and (= "hypr-events" n) (= "b" arg))) @seen))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
