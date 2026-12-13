(ns brygga.sync-e2e
  "Synchronized output (mode 2026) in brygga-panes (T468): a program that
  holds the screen, clears it and only later draws must never show the
  cleared screen. A fake hub speaks the relay protocol to this checkout's
  brygga-panes on the hidden display; grim samples the window while the
  program holds, and the window's main colour says which frame it shows.

  brygga-render, which draws the :mode :window client's panes as a VT
  stream, gets the same holds through its stdin protocol, and must write
  nothing for a held pane until the hold ends or times out.

  Run as snabb verify:sync; brygga-render's check needs no display, then it
  starts its own test-display and runs again inside it with --inner."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [brygga.gfx-check :as gfx]
            [clojure.string :as str])
  (:import [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio ByteBuffer]
           [java.nio.channels ServerSocketChannel SocketChannel]))

(def here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))

(defn panes-bin []
  (or (System/getenv "BRYGGA_PANES")
      (let [bin (str (fs/path here "target" "brygga-panes"))]
        (when (or (not (fs/exists? bin)) (seq (fs/modified-since bin (fs/path here "csrc"))))
          (let [{:keys [exit]} @(p/process {:dir here :inherit true} "snabb" "build")]
            (when-not (zero? exit) (throw (ex-info "building brygga-panes failed" {})))))
        bin)))

;; ---- the relay protocol: a type byte, a 4-byte big-endian length, the payload ----
(defn- send! [^SocketChannel ch t ^String s]
  (let [b (.getBytes s "UTF-8")
        bb (doto (ByteBuffer/allocate (+ 5 (alength b)))
             (.put (byte (int t))) (.putInt (alength b)) (.put b) (.flip))]
    (while (.hasRemaining bb) (.write ch bb))))

(defn- read-frame [^SocketChannel ch]
  (let [h (ByteBuffer/allocate 5)]
    (while (.hasRemaining h) (when (neg? (.read ch h)) (throw (ex-info "hub connection closed" {}))))
    (let [n (.getInt h 1) b (ByteBuffer/allocate n)]
      (while (.hasRemaining b) (.read ch b))
      [(char (.get h 0)) (String. (.array b) "UTF-8")])))

;; ---- what the window shows: its main colour from a PPM screenshot ----
(defn- shot []
  (let [{:keys [out]} (p/sh {:out :bytes} "grim" "-t" "ppm" "-")
        ^bytes b out
        ;; P6\nW H\n255\n
        hdr (loop [i 0 nl 0] (if (= nl 3) i (recur (inc i) (if (= 10 (aget b i)) (inc nl) nl))))
        [w h] (map parse-long (str/split (second (str/split-lines (String. b 0 hdr "US-ASCII"))) #" "))
        px (fn [x y] (let [o (+ hdr (* 3 (+ x (* y w))))] (mapv #(bit-and 0xff (aget b (+ o %))) [0 1 2])))
        cls (fn [[r g bl]] (cond (and (> r 100) (< g 60) (< bl 60)) :red
                                 (and (> g 100) (< r 60) (< bl 60)) :green
                                 (and (> bl 100) (< r 60) (< g 60)) :blue
                                 :else :blank))
        samples (for [i (range 1 10) j (range 1 10)] (cls (px (quot (* i w) 10) (quot (* j h) 10))))]
    (key (apply max-key val (frequencies samples)))))

(defn- shots
  "What the window shows, sampled for MS."
  [ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [acc []] (if (< (System/currentTimeMillis) end) (recur (conj acc (shot))) acc))))

(defn- fill [c] (str "\u001b[48;2;" ({:red "255;0;0" :green "0;255;0" :blue "0;0;255"} c) "m\u001b[2J\u001b[H"))
(def blank "\u001b[0m\u001b[2J\u001b[H")
(def hold "\u001b[?2026h")
(def release "\u001b[?2026l")

(def results (atom []))
(defn- check! [what ok detail]
  (swap! results conj ok)
  (println (if ok "ok  " "FAIL") what (if ok "" (str " " detail))))

(defn- settle [ms] (Thread/sleep ms) (shot))

(defn inner []
  (let [root (str (fs/create-temp-dir {:prefix "brygga-sync"}))
        sock (str root "/hub.sock")
        ss (doto (ServerSocketChannel/open StandardProtocolFamily/UNIX) (.bind (UnixDomainSocketAddress/of sock)))
        proc (p/process {:out (str root "/panes.out") :err (str root "/panes.out")
                         :extra-env {"BRYGGA_PANES_LOG" (str root "/panes.log")}}
                        (panes-bin) "--serve" sock "1")]
    (try
      (let [ch (.accept ss)
            [t hello] (read-frame ch)
            d! #(send! ch \d %)]
        (println "hello:" t hello)
        (send! ch \p "")
        ;; Not a snapshot: brygga-panes shows the stream as it comes.
        (d! (str (apply str (repeat 64 "\r\n")) (fill :red) "frame A"))
        (check! "the first frame shows" (= :red (settle 1500)) (shot))

        ;; 1. A hold, a clear, and the frame only 400 ms later.
        (d! (str hold blank))
        (let [during (shots 400)]
          (d! (str (fill :green) "frame B" release))
          (check! "a held clear never shows (2026h 2J ... text 2026l)" (every? #{:red} during) (frequencies during)))
        (check! "the released frame shows" (= :green (settle 300)) (shot))

        ;; 2. Back to back: one whole held frame, then the next hold starts in the same chunk.
        (d! (str hold (fill :blue) "frame C" release hold blank))
        (let [during (shots 400)]
          (d! (str (fill :red) "frame D" release))
          (check! "back-to-back holds show the first held frame, never the second's clear"
                  (and (every? #{:blue :green} during) (= :blue (last during))) (frequencies during)))
        (check! "the second released frame shows" (= :red (settle 300)) (shot))

        ;; 3. A program that holds and never lets go: after the 1 s timeout the screen shows again.
        (d! (str hold (fill :green) "frame E"))
        (let [early (shots 500)]
          (check! "a hold keeps the last frame while it lasts" (every? #{:red} early) (frequencies early)))
        (check! "a hold that never ends shows after its timeout" (= :green (settle 1200)) (shot))
        (d! (str release (fill :blue) "frame F"))
        (check! "frames after the timeout show" (= :blue (settle 300)) (shot))
        (send! ch \q ""))
      (finally
        (p/destroy-tree proc)
        (.close ss)
        (when (some false? @results) (println (slurp (str root "/panes.log"))))
        (fs/delete-tree root)))
    (let [ok (every? true? @results)]
      (println (if ok "all ok" "FAILED"))
      (System/exit (if ok 0 1)))))

;; ---- brygga-render (:mode :window): its frames are the VT on its stdout ----
(def ^:private latin1 java.nio.charset.StandardCharsets/ISO_8859_1)

(defn- text-of
  "What OUT draws: its bytes without the escape sequences, which move the
  cursor or style what follows. Erasing draws spaces, so a clear shows."
  [out]
  (str/replace out #"\u001b\[[0-9;?<>=]*[ -/]*[@-~]" ""))

(defn render-check
  "Hold, clear and draw later in one pane of brygga-render; what it wrote
  meanwhile. true when every check passed."
  []
  (let [dir (str (fs/create-temp-dir {:prefix "brygga-sync-render"}))]
    (try
      (let [{:keys [render snap]} (#'gfx/build! dir)
            snapshot (:out (p/shell {:out :bytes} snap "40" "10"))
            proc (p/process [render] {:in :stream :out :stream :err :string})
            buf (java.io.ByteArrayOutputStream.)
            _ (future (with-open [^java.io.InputStream o (:out proc)]
                        (let [b (byte-array 65536)]
                          (loop [] (let [n (.read o b)] (when (pos? n) (locking buf (.write buf b 0 n)) (recur)))))))
            written #(locking buf (String. (.toByteArray buf) ^java.nio.charset.Charset latin1))
            in ^java.io.OutputStream (:in proc)
            send! (fn [^bytes b] (.write in b) (.flush in))
            d! (fn [s] (send! (#'gfx/data-frame "b1" (.getBytes ^String s "UTF-8"))))
            ;; What brygga-render writes in MS after F runs.
            during (fn [ms f] (let [n (count (written))] (f) (Thread/sleep ms) (subs (written) n)))
            ok (atom [])
            check! (fn [what pass detail] (swap! ok conj pass) (println (if pass "ok  " "FAIL") "brygga-render:" what (if pass "" (str " " (pr-str detail)))))]
        (send! (#'gfx/text-frame \o "b1"))
        (send! (#'gfx/text-frame \l "b1 0 0 40 10"))
        (send! (#'gfx/text-frame \k ""))
        (send! (#'gfx/data-frame "b1" snapshot))
        (let [a (during 400 #(d! "\u001b[HAAAA"))]
          (check! "the first frame shows" (str/includes? a "AAAA") a))
        (let [held (during 400 #(d! (str hold "\u001b[2J\u001b[H")))]
          (check! "a held clear draws nothing" (= "" (text-of held)) held))
        (let [b (during 400 #(d! (str "BBBB" release)))]
          (check! "the released frame shows" (str/includes? b "BBBB") b))
        (let [c (during 400 #(d! (str hold "\u001b[2J\u001b[HCCCC" release hold "\u001b[2J\u001b[H")))]
          (check! "back-to-back holds show the first held frame, not the second's clear" (str/includes? c "CCCC") c))
        (let [early (during 500 #(d! "DDDD"))]
          (check! "a hold keeps the screen while it lasts" (not (str/includes? early "DDDD")) early))
        (let [late (during 900 (fn []))]
          (check! "a hold that never ends shows after its timeout" (str/includes? late "DDDD") late))
        (send! (#'gfx/text-frame \q ""))
        (.close in)
        (deref proc 5000 nil)
        (every? true? @ok))
      (finally (fs/delete-tree dir)))))

(defn -main [& args]
  (if (some #{"--inner"} args)
    (inner)
    (let [render-ok (render-check)]
      (panes-bin)
      (let [{:keys [exit]} @(p/process {:dir here :inherit true}
                                       "test-display" "--size" "800x600" "--"
                                       (str (fs/which "snabb")) "verify:sync" "--inner")]
        (System/exit (if (and render-ok (zero? exit)) 0 1))))))
