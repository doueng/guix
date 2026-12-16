(ns brygga.pair-live
  (:require [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [brygga.model :refer [pair-label]]
            [brygga.windows :as windows]))

(defn- segel-socket []
  (or (not-empty (System/getenv "SEGEL_SOCKET"))
      (str (System/getenv "XDG_RUNTIME_DIR") "/segel-" (or (System/getenv "WAYLAND_DISPLAY") "wayland-0") ".sock")))

(defn- segel-ctl [expr]
  (with-open [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of (segel-socket)))]
    (let [out (java.nio.channels.Channels/newOutputStream ch)
          in (java.io.BufferedReader. (java.io.InputStreamReader. (java.nio.channels.Channels/newInputStream ch) "UTF-8"))]
      (.write out (.getBytes (str expr "\n") "UTF-8"))
      (.flush out)
      (.shutdownOutput ch)
      (str/trim (or (.readLine in) "")))))

(defn- labels
  [session]
  (let [{:keys [exit out]} (p/sh "rex" "--autostart=false" "block" "ls" "--json" "-s" session)]
    (when (zero? exit)
      (into {} (for [b (:blocks (json/parse-string out true))] [(:block_id b) (:label b)])))))

(defn stacked?
  [top bottom]
  (let [[tx ty] (:at top) [tw th] (:size top) [bx by] (:at bottom) [bw _] (:size bottom)]
    (and (= tx bx) (= tw bw) (>= by (+ ty th)))))

(defn pairs
  [wf labels clients]
  (let [by-addr (into {} (map (juxt :address identity)) clients)
        shown? #(some-> % :size first pos?)]
    (vec (for [[block l] labels
               :let [{:keys [owner]} (pair-label l)
                     o (some-> (get-in wf [:wins owner]) by-addr)
                     w (some-> (get-in wf [:wins block]) by-addr)]
               :when (and owner (shown? o) w)]
           {:owner o :pair w}))))

(defn -main [& _]
  (let [fails (atom 0)
        check! (fn [name ok detail]
                 (when-not ok (swap! fails inc))
                 (println (if ok "PASS" "FAIL") name (if ok "" (str "- " detail))))
        arglists (segel-ctl "(pr-str (:arglists (meta #'segel.state/reconcile-rex-tabs)))")]
    (check! "the running segel takes :below (a Tern pair under its owner)"
            (str/includes? arglists "below")
            (str "reconcile-rex-tabs takes " arglists ": segel is older than segel d9458b56; make system from an up-to-date ~/projects/segel, then log out and in"))
    (let [wf (edn/read-string (slurp (windows/windows-file)))
          clients (json/parse-string (segel-ctl "[:hyprctl \"clients\"]") true)
          ps (pairs wf (labels (:session wf)) clients)]
      (if (empty? ps)
        (println "SKIP no Tern pair on screen (open varv in Tern under Rex to check the stacking)")
        (doseq [{:keys [owner pair]} ps]
          (check! (str "pair " (:address pair) " stacks under " (:address owner) " (" (:title owner) ")")
                  (stacked? owner pair)
                  (pr-str {:owner (select-keys owner [:at :size]) :pair (select-keys pair [:at :size])})))))
    (println (if (zero? @fails) "pair-live: every check passes" (str "pair-live: " @fails " FAILED")))
    (System/exit (if (zero? @fails) 0 1))))
