(ns brygga.hints-e2e
  "Tiny fingers in the windows mode (T272), end to end on the hidden test
  display (T200): a throwaway Rex server, the hub with brygga-panes drawing a
  window per pane inside a nested segel of this checkout's config (T341), as
  under the person's segel. A pane prints a URL, a path and a hash;
  mx.hints.open, what segel's Super+Y runs, must have segel label each token
  over the pane's window, and typing the URL's label must copy it. Then
  make refresh's handover (o7421): the pane's terminal in brygga-panes and
  Rex's must keep one grid, so the labels land on the rows the window draws.
  And with the person's padding and wide, combining and emoji characters,
  each label starts at its token's first cell, measured in pixels (o9828).

    bb verify:hints [--keep]   (BRYGGA_HINTS_SHOT=FILE.png screenshots the labels,
                                BRYGGA_HINTS_SHOTS=DIR the measured ones)"
  (:require [babashka.classpath :as cp]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [brygga.nested-segel :as nv]
            [brygga.verify :as v]
            [rexmux.testserver :as ts]))

(def ^:private here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def ^:private checkout (str (fs/canonicalize (fs/path here ".." ".." ".."))))
(cp/add-classpath (str checkout "/desktop/lib"))
(require '[stale.panes :as panes])
(def display "brygga-hints")
(def pane-class "dev.engstrand.RexPane")
(def url "https://example.com/t272-hint")
(def results (atom []))

(defn- check! [name ok & [detail]]
  (swap! results conj {:name name :ok (boolean ok) :detail detail})
  (println (if ok "PASS" "FAIL") (str "hints: " name) (if detail (str "- " detail) ""))
  ok)

(defn- wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 100) (recur (+ t 100))))))

(defn- api [s method & [params]]
  (let [{:keys [exit out err]} (ts/rex! s "api" "call" method (json/generate-string (or params {})))]
    (when-not (zero? exit) (throw (ex-info (str method ": " err) {})))
    (json/parse-string out true)))

(defn- session [s label] (some #(when (= label (:label %)) %) (:sessions (api s "session.list"))))

(defn- start! [root tag argv env]
  (let [f (str root "/" tag ".sh")]
    (spit f (str "#!/bin/sh\n" (str/join "\n" (for [[k x] env] (str "export " k "='" x "'")))
                 "\ncd '" here "' && exec " (str/join " " (map #(str "'" % "'") argv)) "\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    (p/process {:out (str root "/" tag ".out") :err (str root "/" tag ".out")}
               "test-display" "--name" display "exec" "--" "dbus-run-session" "--" f)))

(defn- kill-ours!
  "Every process whose command line names ROOT: this run's brygga-panes and
  helpers, never the person's."
  [root]
  (doseq [pid (keep #(parse-long (str/trim %)) (str/split-lines (str (:out (p/sh "pgrep" "-f" "--" root)))))]
    (p/sh "kill" (str pid))))

(defn- asked
  "The tiny fingers the hub asked for, {:rects :texts :window :grid}, from its
  log's Nth hints line."
  [root n]
  (some-> (wait-for 8000 #(nth (filter (fn [l] (str/starts-with? l "hints ")) (str/split-lines (slurp (str root "/hub.log")))) n nil))
          (subs (count "hints ")) edn/read-string))

(defn- panes-pid
  "The brygga-panes this run started, found by its command line (ROOT)."
  [root]
  (some #(parse-long (str/trim %)) (str/split-lines (str (:out (p/sh "pgrep" "-f" (str "brygga-panes --open " root)))))))

(defn- panes-ask
  "LINE's answer from brygga-panes PID's control socket."
  [pid line]
  (let [env (into {} (keep #(let [[k v] (str/split % #"=" 2)] (when v [k v])))
                  (str/split (slurp (java.io.FileReader. (str "/proc/" pid "/environ"))) #"\x00"))
        path (str (get env "XDG_RUNTIME_DIR" "/tmp") "/brygga-panes-"
                  (str/replace (get env "WAYLAND_DISPLAY" "wayland-0") "/" "_") ".sock")]
    (with-open [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of path))]
      (let [out (java.nio.channels.Channels/newOutputStream ch)]
        (.write out (.getBytes (str line "\n") "UTF-8"))
        (.flush out)
        (slurp (java.nio.channels.Channels/newInputStream ch))))))

(defn- first-slot
  "The first tab's window, whose title the hub sets to \"1 ...\"."
  [root]
  (last (keep #(second (re-matches #"title (\d+) 1 .*" %)) (str/split-lines (slurp (str root "/hub.log"))))))

(defn- drawn
  "The rows the first tab's window draws: brygga-panes' own terminal, which
  can differ from Rex's."
  [root]
  (str/split-lines (panes-ask (panes-pid root) (str "screen " (first-slot root)))))

(defn- grid
  "The first tab's window's grid, [cols rows], as brygga-panes lists it."
  [root]
  (let [slot (first-slot root)]
    (some #(let [[s _ g] (str/split % #" ")] (when (= s slot) (mapv parse-long (str/split g #"x"))))
          (str/split-lines (panes-ask (panes-pid root) "list")))))

(defn- after-handover!
  "The bad state of T272's o7421: make refresh hands the pane to a new
  brygga-panes while its window shares the screen with the old one, so the
  new window starts half as tall and grows while the snapshot's long history
  is still decoding. Its terminal must still show Rex's screen, and tiny
  fingers must label a path on the row the window shows it on."
  [root s sid block segel]
  (ts/rex! s "send" "-s" sid "-b" block (str "seq -f 'history line %g of a long scrollback that fills the rows' 1 3000; echo /tmp/t272/bottom.txt\r"))
  (wait-for 20000 #(str/includes? (str (:out (ts/rex! s "capture" "-s" sid "-b" block "--trim"))) "bottom.txt\n"))
  (Thread/sleep 1000)
  (let [from (count (slurp (str root "/panes.log")))]
    (check! "make refresh hands the pane window to a new brygga-panes"
            (str/starts-with? (str (panes/ask-hub! (str root "/hub.sock") 40000)) "done"))
    (check! "the new window paints the whole snapshot"
            (wait-for 60000 #(re-find #"painted [1-9]\d* bytes" (subs (slurp (str root "/panes.log")) from)))))
  (Thread/sleep 1500)
  (let [rex (let [{:keys [columns rows]} (json/parse-string (:out (ts/rex! s "block" "call" "-s" sid "-b" block "size" "{}")) true)] [columns rows])
        shown (drawn root)
        rex-rows (vec (take-last (count shown) (str/split-lines (str (:out (ts/rex! s "capture" "-s" sid "-b" block))))))
        row-of (fn [ls] (some (fn [[i l]] (when (str/includes? l "bottom.txt") i)) (map-indexed vector ls)))]
    (check! "after the handover Rex's terminal has the window's grid"
            (= rex (grid root))
            (pr-str {:rex rex :window (grid root) :list (panes-ask (panes-pid root) "list")}))
    ;; Super+Y labels the focused pane, which the handover may have moved.
    (api s "session.focus_block" {:session_id sid :block_id block})
    (Thread/sleep 1500)
    (ts/rex! s "-C" "brygga" "do" "mx.hints.open")
    ;; Labelled over the window, the path's label is on the row it shows on.
    ;; (After a handover the hub can lose a tab's window for a while and list
    ;; the hints instead; this checks the rows only when it labels.)
    (when-let [a (asked root 2)]
      (let [label (some (fn [[l t]] (when (= "/tmp/t272/bottom.txt" t) l)) (:texts a))
            r (some #(when (= label (:label %)) %) (:rects a))
            {wy :y scale :scale} (:window a)
            ;; The grid brygga-panes reports: its cell and padding in pixels.
            [_ _ _ ch _ pad-y] (:grid a)
            row (when (and r ch pad-y) (Math/round (/ (- (* (- (:y r) wy) scale) pad-y) (double ch))))]
        (check! "tiny fingers label the path on the row the window draws it on"
                (and row (= row (row-of shown)))
                (pr-str {:label-row row :drawn-row (row-of shown) :rect r}))))))

(defn- ppm
  "grim's PPM screenshot F: {:w :h :px}, PX its RGB bytes."
  [f]
  (let [^bytes b (fs/read-all-bytes f)
        ws? #(Character/isWhitespace (char (aget b %)))
        [toks at] (loop [i 0 toks []]
                    (if (= 4 (count toks))
                      [toks (inc i)]
                      (let [i (loop [i i] (if (ws? i) (recur (inc i)) i))
                            j (loop [j i] (if (ws? j) j (recur (inc j))))]
                        (recur j (conj toks (String. b (int i) (int (- j i)) "US-ASCII"))))))
        [_ w h] toks]
    {:w (parse-long w) :h (parse-long h) :px (java.util.Arrays/copyOfRange b (int at) (alength b))}))

(defn- marked
  "The top left pixel of each band of rows in IMG holding the background the
  test gives the tokens it measures, rgb(250,0,125): [[x y] ...] top down."
  [{:keys [w h ^bytes px]}]
  (let [marked? (fn [x y] (let [i (* 3 (+ x (* y w)))
                                 r (bit-and 0xff (aget px i)) g (bit-and 0xff (aget px (+ 1 i))) b (bit-and 0xff (aget px (+ 2 i)))]
                             (and (< (abs (- r 250)) 4) (< g 4) (< (abs (- b 125)) 4))))
        rows (vec (for [y (range h)] (first (filter #(marked? % y) (range w)))))]
    (loop [y 0 out [] band nil]
      (cond (= y h) (cond-> out band (conj band))
            (rows y) (recur (inc y) out (if band (update band 0 min (rows y)) [(rows y) y]))
            :else (recur (inc y) (cond-> out band (conj band)) nil)))))

(defn- changed-from
  "The top left pixel of what changed between screenshots A and B in the
  rows Y0 to Y1, [x y], or nil: there segel drew a label."
  [{:keys [w ^bytes px]} {^bytes px2 :px} y0 y1]
  (let [diff? (fn [x y] (let [i (* 3 (+ x (* y w)))]
                          (some #(< 24 (abs (- (bit-and 0xff (aget px (+ i %))) (bit-and 0xff (aget px2 (+ i %)))))) [0 1 2])))
        hits (for [y (range (max 0 y0) y1) :let [x (first (filter #(diff? % y) (range w)))] :when x] [x y])]
    (when (seq hits) [(reduce min (map first hits)) (reduce min (map second hits))])))

(def ^:private wide-tokens
  "Tokens after characters whose cells and chars differ (o9828): CJK (one
  char, two cells), a combining accent (one char, no cell), an emoji (two
  chars, two cells), each on a row of its own, a blank row between, on a
  background nothing else draws."
  [["\\344\\270\\255\\346\\226\\207 " "/tmp/t272/wide.txt"]
   ["e\\314\\201 ok " "/tmp/t272/mark.txt"]
   ["\\360\\237\\230\\200 " "/tmp/t272/emoji.txt"]])

(defn- on-cells!
  "o9828: with the person's padding (Ghostty's config-file, as theirs reads
  tokens.conf) and characters wider or narrower than one char, each label's
  rectangle starts at the first pixel the window draws its token on. The
  pixels are the oracle, in the display's own frame: grim finds each token
  by its background before the labels, and each label by what it changed."
  [root s sid block segel n]
  (ts/rex! s "send" "-s" sid "-b" block
           (str "clear; printf '"
                (str/join (for [[pre tok] wide-tokens] (str "\\n\\n" pre "\\033[48;2;250;0;125m" tok "\\033[0m")))
                "\\n'\r"))
  (wait-for 5000 #(str/includes? (str (:out (ts/rex! s "capture" "-s" sid "-b" block "--trim"))) "emoji.txt\n"))
  (Thread/sleep 1200)
  (let [before (str root "/cells-before.ppm")]
    (p/sh "test-display" "--name" display "exec" "--" "grim" "-t" "ppm" before)
    (p/sh "test-display" "--name" display "exec" "--" "grim" (str root "/cells-before.png"))
    (ts/rex! s "-C" "brygga" "do" "mx.hints.open")
    (let [a (asked root n)
          shown (wait-for 8000 #(not-empty (nv/hints segel)))
          _ (Thread/sleep 500)
          labels (str root "/cells-labels.ppm")
          _ (p/sh "test-display" "--name" display "exec" "--" "grim" "-t" "ppm" labels)
          _ (p/sh "test-display" "--name" display "exec" "--" "grim" (str root "/cells-labels.png"))
          img (ppm before)
          drawn (marked img)
          want (for [[_ tok] wide-tokens] (some (fn [[l t]] (when (= tok t) l)) (:texts a)))
          ;; Tokens are two rows apart: a row above and one below hold only theirs.
          got (for [[_ y] drawn] (changed-from img (ppm labels) (- y 24) (+ y 40)))]
      (when-let [d (not-empty (System/getenv "BRYGGA_HINTS_SHOTS"))]
        (fs/create-dirs d)
        (doseq [f ["cells-before.png" "cells-labels.png"]] (fs/copy (str root "/" f) (str d "/" f) {:replace-existing true})))
      (check! "the window draws each measured token" (= (count wide-tokens) (count drawn)) (pr-str drawn))
      (doseq [[[_ tok] l g d] (map vector wide-tokens want got drawn)]
        (check! (str "the label of " tok " starts at its first cell")
                (and g d (every? #(<= (abs %) 2) (map - g d)))
                (pr-str {:label l :label-at g :drawn-at d :rect (some #(when (= l (:label %)) %) (:rects a))
                         :shown (some #(when (= l (:label %)) %) shown)})))
      (when-let [l (first (remove nil? want))] (nv/type! segel l))
      (wait-for 3000 #(nil? (nv/hints segel))))))

(defn- fake-relay!
  "A window's relay to the hub on SOCK that only says HELLO (\"SLOT COLS
  ROWS\") and drains what the hub sends: {:send (fn [type text]) :close (fn [])}."
  [sock hello]
  (let [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of sock))
        ^java.io.OutputStream out (java.nio.channels.Channels/newOutputStream ch)
        in (java.nio.channels.Channels/newInputStream ch)
        send (fn [t text] (let [b (.getBytes ^String text "UTF-8") n (alength b)
                                f (byte-array (concat (map unchecked-byte [(int t) (bit-shift-right n 24) (bit-shift-right n 16) (bit-shift-right n 8) n]) b))]
                            (locking out (.write out f) (.flush out))))]
    (future (let [buf (byte-array 65536)] (while (pos? (.read in buf)))))
    (send \h hello)
    {:send send :close #(.close ch)}))

(defn- old-window-sizes!
  "Deterministically, what a handover does by chance: two relays for the
  first tab's slot, the new one's hello last, then a size from the old
  one. Rex must keep the new window's grid."
  [root s sid block]
  (let [slot (first-slot root)
        size #(let [{:keys [columns rows]} (json/parse-string (:out (ts/rex! s "block" "call" "-s" sid "-b" block "size" "{}")) true)] [columns rows])
        old (fake-relay! (str root "/hub.sock") (str slot " 80 24"))
        _ (Thread/sleep 500)
        new (fake-relay! (str root "/hub.sock") (str slot " 90 30"))]
    (try
      (check! "the new window's hello sizes the pane" (wait-for 5000 #(= [90 30] (size))) (pr-str (size)))
      ((:send old) \s "40 12")
      (Thread/sleep 1500)
      (check! "a size from the handover's old window leaves the pane at the new one's"
              (= [90 30] (size)) (pr-str {:rex (size)}))
      (finally ((:close old)) ((:close new))))))

(defn run! [root]
  (p/sh "test-display" "--name" display "--size" "1600x1000" "start")
  (let [segel (nv/start! root display (str checkout "/desktop/configs/segel"))
        bin (ts/stubs! (str root "/stubs"))
        _ (fs/create-sym-link (str bin "/rex") (ts/rex-bin))
        s (ts/start! {:path-prepend bin})
        config (str root "/config.edn")
        ;; The person's Ghostty config sets the padding in a file it includes
        ;; (config-file = ?tokens.conf, T447); brygga-panes reads it so (o9828).
        _ (fs/create-dirs (str (:root s) "/config/ghostty"))
        _ (fs/copy (str checkout "/desktop/configs/ghostty/tokens.conf") (str (:root s) "/config/ghostty/tokens.conf"))
        _ (spit (str (:root s) "/config/ghostty/config") "config-file = ?tokens.conf\n")
        _ (v/config! s config [{:label "shell"} {:label "two"} {:label "three"} {:label "four"}])
        ;; The test XDG_RUNTIME_DIR holds the nested segel's socket under its
        ;; own name, where the panes look for it.
        env0 (with-redefs [v/display display] (v/client-env s root config))
        run-dir (str (:root s) "/run")
        wd (str (fs/path (fs/parent (fs/path (get env0 "WAYLAND_DISPLAY"))) (:wayland segel)))
        _ (fs/create-sym-link (str run-dir "/" (:wayland segel)) wd)
        env (merge env0 (nv/env segel true)
                   {"BRYGGA_WINDOWS_SOCKET" (str root "/hub.sock")
                    "BRYGGA_WM" "segel" "BRYGGA_LOG" (str root "/hub.log") "BRYGGA_PANES_MODE" "own"
                    "BRYGGA_PANES_LOG" (str root "/panes.log")

                    "BRYGGA_PANES" (str (fs/path (fs/parent (v/render-bin)) "brygga-panes"))})
        hub (start! root "hub" [(str (fs/which "snabb")) "-Xmx32m" "windows"] env)
        panes #(filter (fn [w] (= pane-class (:class w))) (nv/ctl segel '(vec (segel.main/windows))))
        clip (str root "/clipboard")]
    (try
      (check! "segel's Super+Y runs tiny fingers"
              (= "Copy visible text by hint"
                 (nv/ctl segel '(some #(when (= "SUPER+Y" (:chord %)) (:label %)) (:bindings @segel.main/keyreg)))))
      (let [sid (:session_id (wait-for 30000 #(session s "main")))]
        (check! "the hub makes the session" sid)
        (check! "a window in segel for the shell pane" (wait-for 30000 #(= 4 (count (panes))))
                (pr-str (nv/ctl segel '(vec (segel.main/windows)))))
        (Thread/sleep 1500)
        (let [block (:focused_block_id (first (:windows (api s "session.view" {:session_id sid}))))]
          (api s "session.focus_block" {:session_id sid :block_id block})
          (ts/rex! s "send" "-s" sid "-b" block (str "clear; printf '\\n%s\\n/tmp/t272/notes.txt  1a2b3c4d5e6f\\n' " url "\r"))
          (wait-for 5000 #(str/includes? (str (:out (ts/rex! s "capture" "-s" sid "-b" block "--trim"))) "1a2b3c4d5e6f"))
          (Thread/sleep 1200)
          ;; What Super+Y runs, against this test's server rather than the person's.
          (ts/rex! s "-C" "brygga" "do" "mx.hints.open")
          (let [a (asked root 0)
                label (some (fn [[l t]] (when (= url t) l)) (:texts a))
                shown (wait-for 8000 #(not-empty (nv/hints segel)))
                target (some #(when (= label (:label %)) %) shown)]
            (check! "tiny fingers label the URL, the path and the hash"
                    (every? (set (vals (:texts a))) [url "/tmp/t272/notes.txt" "1a2b3c4d5e6f"])
                    (pr-str a))
            (check! "segel draws the URL's label at its place in the pane's window"
                    (and target (pos? (:w target)) (pos? (:h target)))
                    (pr-str {:shown shown :label label}))
            ;; BRYGGA_HINTS_SHOT=FILE.png: the display with the labels up.
            (when-let [f (not-empty (System/getenv "BRYGGA_HINTS_SHOT"))]
              (Thread/sleep 300)
              (p/sh "test-display" "--name" display "exec" "--" "grim" f))
            (nv/type! segel label)
            (check! "typing its label copies the URL" (wait-for 5000 #(= url (slurp clip)))
                    (when (fs/exists? clip) (slurp clip)))
            (check! "the labels are gone after the pick" (wait-for 3000 #(nil? (nv/hints segel)))))
          (on-cells! root s sid block segel 1)
          (after-handover! root s sid block segel)
          (old-window-sizes! root s sid block)))
      (finally
        (p/destroy-tree hub)
        (kill-ours! root)
        (nv/stop! segel)
        (try (ts/stop! s) (catch Exception _ nil))
        (p/sh "test-display" "--name" display "stop"))))
  (every? :ok @results))

(defn -main [& args]
  (let [root (str (fs/create-temp-dir {:prefix "brygga-hints-"}))
        ok (try (run! root) (catch Throwable e (check! "the run" false (or (ex-message e) (str e)))))]
    (spit (str root "/results.edn") (pr-str @results))
    (println (format "hints: %d checks, %d failed; logs in %s" (count @results) (count (remove :ok @results)) root))
    (when (and ok (not (some #{"--keep"} args))) (fs/delete-tree root))
    (System/exit (if ok 0 1))))
