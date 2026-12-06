(ns brygga.gfx-check
  "brygga-render passes a pane's position-free Kitty graphics commands on to
  Ghostty, with q=2, and draws the pane's Unicode placeholder cells, which
  is how varv's Emacs shows images inside brygga. The real binary is
  built, given a snapshot (test/brygga/snapshot.c) and graphics bytes in the
  frames bb would send, and its terminal output is read.
  bb gfx-check, in make test ONLY=brygga."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(def here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def ^:private latin1 java.nio.charset.StandardCharsets/ISO_8859_1)

(defn- build!
  "brygga-render and the snapshot helper, compiled into a temp dir; their paths."
  [dir]
  (let [repo (str (fs/canonicalize (fs/path here ".." ".." "..")))
        render (str dir "/brygga-render") snap (str dir "/snapshot")
        cc (fn [out src] (str "gcc -O2 -Wall -Wextra -o " out " " src " -lghostty-vt -lpthread"))]
    (p/shell {:dir repo} "guix" "shell" "-L" "modules" "gcc-toolchain"
             "-e" "(@ (engstrand packages ghostty) libghostty-vt)" "--" "sh" "-c"
             (str (cc render (str here "/csrc/brygga-render.c")) " && "
                  (cc snap (str here "/test/brygga/snapshot.c"))))
    {:render render :snap snap}))

(defn- frame ^bytes [type ^bytes payload]
  (let [n (alength payload)]
    (byte-array (concat [(byte (int type)) (unchecked-byte (bit-shift-right n 24)) (unchecked-byte (bit-shift-right n 16))
                         (unchecked-byte (bit-shift-right n 8)) (unchecked-byte n)]
                        payload))))

(defn- text-frame [type ^String s] (frame type (.getBytes s "UTF-8")))
(defn- data-frame [block ^bytes b] (frame \d (byte-array (concat (.getBytes (str block "\u0000") "UTF-8") b))))

(defn apc [control payload] (str "\u001b_G" control (when payload (str ";" payload)) "\u001b\\"))

(def stream
  "What a program writes, in the order it does, cut where the test cuts it."
  [(apc "a=T,U=1,i=7,c=2,r=1,f=100,t=f,q=1" "L3RtcC94LnBuZw==") ; virtual placement: on
   (apc "a=T,i=8,f=100,t=f" "eA==")                            ; direct placement: dropped
   (apc "a=q,i=9,f=24,s=1,v=1" "AAAA")                          ; a query: dropped
   (apc "a=t,i=10,f=24,s=1,v=1,m=1" "AA")                       ; chunked transmit: on
   (apc "m=0" "AA")                                             ;   and its last chunk
   (apc "a=T,i=11,f=24,s=1,v=1,m=1" "BB")                       ; chunked direct: dropped
   (apc "m=0" "BB")                                             ;   with its last chunk
   (apc "a=d,d=a" nil)                                          ; delete all: dropped
   (apc "a=d,d=I,i=12" nil)                                     ; delete by id: on
   "\u001b_Xnot graphics\u001b\\"                                ; another APC: dropped
   ;; Two placeholder cells of image 7, row 0, columns 0 and 1.
   "\u001b[38;2;0;0;7m\udbfb\udeee\u0305\u0305\udbfb\udeee\u0305\u030d\u001b[0m"
   ;; Cut in the middle: the scanner keeps state across frames.
   (apc "a=p,U=1,i=13,c=1,r=1" nil)])

(def expected
  ["\u001b_Ga=T,U=1,i=7,c=2,r=1,f=100,t=f,q=2;L3RtcC94LnBuZw==\u001b\\"
   "\u001b_Ga=t,i=10,f=24,s=1,v=1,m=1,q=2;AA\u001b\\"
   "\u001b_Gm=0,q=2;AA\u001b\\"
   "\u001b_Ga=d,d=I,i=12,q=2\u001b\\"
   "\u001b_Ga=p,U=1,i=13,c=1,r=1,q=2\u001b\\"])

(defn run
  "brygga-render's terminal output after one pane got STREAM."
  [{:keys [render snap]}]
  (let [snapshot (:out (p/shell {:out :bytes} snap "40" "10"))
        bytes (.getBytes ^String (apply str stream) "UTF-8")
        cut (- (alength bytes) 9)
        proc (p/process [render] {:in :stream :out :stream :err :string})
        out (future (with-open [o (:out proc)] (.readAllBytes ^java.io.InputStream o)))
        in ^java.io.OutputStream (:in proc)
        send! (fn [^bytes b] (.write in b) (.flush in))]
    (send! (text-frame \o "b1"))
    (send! (text-frame \l "b1 0 0 40 10"))
    (send! (text-frame \k ""))
    (send! (data-frame "b1" (byte-array (concat snapshot (take cut bytes)))))
    (Thread/sleep 300)
    (send! (data-frame "b1" (byte-array (drop cut bytes))))
    (Thread/sleep 500)
    (send! (text-frame \q ""))
    (.close in)
    (String. ^bytes (deref out 5000 (byte-array 0)) latin1)))

(defn check [out]
  (let [utf8 (String. (.getBytes ^String out latin1) "UTF-8")
        sent (vec (re-seq #"\u001b_G[^\u001b]*\u001b\\" out))]
    (remove nil?
            [(when (not= expected sent)
               (str "forwarded graphics commands:\n  got  " (pr-str sent) "\n  want " (pr-str expected)))
             (when-not (str/includes? out "38;2;0;0;7m")
               "the placeholder cells lost their image-id colour")
             (when-not (str/includes? utf8 "\udbfb\udeee\u0305\u0305\udbfb\udeee\u0305\u030d")
               "the placeholder cells lost their diacritics")])))

(defn -main [& _]
  (let [dir (str (fs/create-temp-dir {:prefix "brygga-gfx-"}))]
    (try
      (let [problems (check (run (build! dir)))]
        (if (seq problems)
          (do (doseq [x problems] (println "FAIL" x)) (System/exit 1))
          (println "ok: brygga-render passes Kitty graphics through and draws placeholders")))
      (finally (fs/delete-tree dir)))))
