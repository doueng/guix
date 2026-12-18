(ns varv.kaj-history-test
  "The phone's Term history (T571): varv.kaj/pane-history gives the last N
  scrollback rows of a pane, oldest first, and none of the screen, even when
  kaj's 64 KiB reply buffer cuts a long `read` off. The oracle is a fake kaj
  on a Unix socket holding a model pane (scrollback rows, screen rows, alt
  screen or not) and answering `read` as kaj's readPlainText does."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [varv.kaj :as kaj]
            [varv.props :as props])
  (:import [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio ByteBuffer]
           [java.nio.channels ServerSocketChannel SocketChannel]))

(def ^:private cap 65536)

(defn- kaj-read
  "What kaj's `read` answers for PANE {:sb [...] :screen [...] :alt? bool} and
  N scrollback rows: the last N scrollback rows (none on the alt screen),
  the screen down to its last non-blank row, a newline after each row, cut
  off at the 64 KiB buffer."
  [{:keys [sb screen alt?]} n]
  (let [take-n (if alt? 0 (min n (count sb)))
        screen (vec (reverse (drop-while str/blank? (reverse screen))))
        rows (concat (take-last take-n sb) screen)
        txt (if (seq rows) (str (str/join "\n" rows) "\n") "")
        b (.getBytes ^String txt "UTF-8")]
    (java.util.Arrays/copyOf b (int (min cap (alength b))))))

(defn- serve!
  "A fake kaj on a fresh socket answering `read <id> <n>` for PANE as pane 1.
  Returns [path stop!]."
  [pane]
  (let [dir (str (fs/create-temp-dir {:prefix "kaj-hist"}))
        path (str dir "/kaj.sock")
        srv (ServerSocketChannel/open StandardProtocolFamily/UNIX)]
    (.bind srv (UnixDomainSocketAddress/of path))
    (future
      (try
        (loop []
          (with-open [^SocketChannel ch (.accept srv)]
            (let [buf (ByteBuffer/allocate 256)]
              (loop [] (.read ch buf) (when-not (some #{10} (take (.position buf) (.array buf))) (recur)))
              (let [cmd (str/trim (String. (.array buf) 0 (.position buf) "UTF-8"))
                    [_ id n] (re-matches #"read (\d+) (\d+)" cmd)
                    out (if (= "1" id)
                          (kaj-read pane (parse-long n))
                          (.getBytes "{\"ok\":false,\"error\":\"no-pane\"}\n" "UTF-8"))
                    ob (ByteBuffer/wrap out)]
                (while (.hasRemaining ob) (.write ch ob)))))
          (recur))
        (catch Exception _ nil)))
    [path (fn [] (.close srv) (fs/delete-tree dir))]))

(def ^:private gen-long-row
  "A full row of three-byte glyphs: about a hundred of them fill kaj's 64 KiB."
  (gen/fmap #(apply str (repeat % "█")) (gen/choose 150 208)))

(def ^:private gen-row
  (gen/frequency [[1 (gen/return "")]
                  [6 (gen/fmap str/join (gen/vector (gen/elements ["a" "Z" "-" " " "日" "😀" "│"]) 1 40))]
                  [1 gen-long-row]]))

(def ^:private gen-pane
  (gen/let [sb (gen/vector gen-row 0 40)
            ;; a long block of full rows past 64 KiB, drawn as one count so it shrinks fast
            bulk-n (gen/frequency [[2 (gen/return 0)] [1 (gen/choose 60 400)]])
            bulk-row gen-long-row
            screen (gen/frequency [[1 (gen/return [])] [4 (gen/vector gen-row 0 30)]])
            blank-tail (gen/vector (gen/return "") 0 5)
            alt? (gen/frequency [[4 (gen/return false)] [1 (gen/return true)]])]
    {:sb (into (vec (repeat bulk-n bulk-row)) sb) :screen (into screen blank-tail) :alt? alt?}))

(deftest property-history-is-the-last-n-scrollback-rows
  (props/check
   "pane history" 60
   (prop/for-all [pane gen-pane
                  n (gen/frequency [[3 (gen/elements [0 1 10 1000 2000])] [2 (gen/choose 0 1500)]])]
     (let [[path stop!] (serve! pane)]
       (try
         (let [{:keys [ok lines]} (kaj/pane-history path 1 n)
               want (if (:alt? pane) [] (vec (take-last (min n (count (:sb pane))) (:sb pane))))
               full-bytes (alength ^bytes (kaj-read pane n))]
           (props/reached! :cut-at-64k (and (not (:alt? pane)) (pos? n) (>= full-bytes cap)))
           (props/reached! :alt-screen (and (:alt? pane) (seq (:sb pane)) (pos? n)))
           (props/reached! :blank-screen (and (seq want) (every? str/blank? (:screen pane))))
           (and ok
                ;; never a screen row, never out of order: a suffix of the scrollback
                (= (vec (take-last (count lines) want)) lines)
                ;; and all of it unless kaj's buffer forced fewer rows
                (or (= want lines) (>= full-bytes cap))
                ;; when cut, at least a few kilobytes' worth still come back
                (or (empty? want) (seq lines))))
         (finally (stop!)))))
   :reach #{:cut-at-64k :alt-screen :blank-screen}))

(deftest history-errors-pass-through
  (let [[path stop!] (serve! {:sb ["x"] :screen ["$"]})]
    (try
      (is (= {:ok false :error "no-pane"} (kaj/pane-history path 2 10)))
      (is (= {:ok false :error "invalid pane-id"} (kaj/pane-history path "1;x" 10)))
      (is (= {:ok true :pane-id 1 :lines ["x"]} (kaj/pane-history path 1 10)))
      (finally (stop!))))
  (is (false? (:ok (kaj/pane-history "/nonexistent/kaj.sock" 1 10)))))
