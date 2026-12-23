(ns resume-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [resume])
  (:import [java.security MessageDigest]
           [java.util Base64]))

(def token "dummy-token-replace-me")

(defn- mac-of [s] (second (re-find #":mac=([0-9a-f]{64})\u001b\\$" s)))

(deftest the-protocols-examples
  (is (= "9dbb99bfb856749a87563839d7ce9062818d78cf25909db93f309e0cd3b1909b"
         (mac-of (resume/sequence-for {:pid 74877 :time 1795543200 :argv ["nvim" "-S" "/home/user/.local/state/nvim/sessions/8f2c1d.vim"]} token))))
  (is (= "c30603369f98fef581a4098be889175b0c74f0641e49f8b25f4326cb38f97c93"
         (mac-of (resume/sequence-for {:pid 74877 :time 1795543200 :clear true} token))))
  (is (= "35cb909805c380336efd3689a125acc774a9dec8422a1d21492ebec06ca758e1"
         (mac-of (resume/sequence-for {:pid 74877 :time 1795543200 :argv ["lazygit"] :cwd "/home/user/src/project"} token))))
  (is (= (str "\u001b]7577;pid=90412:time=1795543200:argv=cmVzdW1lLXdyYXA=,c3No,ZGV2Ym94"
              ":mac=e76149d0ba54a83570ffab0583867dacdfa23928ba9d18604f0badea88b62b65\u001b\\")
         (resume/sequence-for {:pid 90412 :time 1795543200 :argv ["resume-wrap" "ssh" "devbox"]} token))))

(deftest what-cannot-be-reported-is-not
  (testing "a control character, a relative program or cwd, a flag as the program"
    (is (nil? (resume/body {:pid 1 :time 1 :argv ["pi" "a\nb"]})))
    (is (nil? (resume/body {:pid 1 :time 1 :argv ["pi" "a\u009bb"]})))
    (is (nil? (resume/body {:pid 1 :time 1 :argv ["bin/pi"]})))
    (is (nil? (resume/body {:pid 1 :time 1 :argv ["-x"]})))
    (is (nil? (resume/body {:pid 1 :time 1 :argv [""]})))
    (is (nil? (resume/body {:pid 1 :time 1 :argv ["pi"] :cwd "proj"}))))
  (testing "more than 64 elements, or a sequence past 2048 bytes"
    (is (nil? (resume/body {:pid 1 :time 1 :argv (vec (cons "pi" (repeat 64 "x")))})))
    (is (nil? (resume/sequence-for {:pid 1 :time 1 :argv ["pi" (apply str (repeat 1600 "x"))]} token))))
  (testing "no pid or time"
    (is (nil? (resume/body {:pid 0 :time 1 :argv ["pi"]})))))

(deftest nothing-without-a-token-or-a-terminal
  (is (nil? (resume/token {})))
  (is (nil? (resume/token {"OSC7577_TOKEN" "short"})) "a malformed token is no token")
  (is (nil? (resume/report! {:pid 1 :argv ["pi"]} {:env {} :tty "/dev/null"})))
  (let [f (str (java.io.File/createTempFile "tty" ""))]
    (is (some? (resume/report! {:pid 1 :argv ["pi"]} {:env {"OSC7577_TOKEN" "abcdefghijklmnopqrstuvwxyz"} :tty f})))
    (is (str/starts-with? (slurp f) "\u001b]7577;pid=1:time="))))

(deftest a-report-reaches-a-real-terminal
  (let [lib (str (babashka.fs/canonicalize "../../lib"))
        p ((requiring-resolve 'snabb.pty/spawn)
           ["snabb" "-cp" lib "-e" "(require 'resume) (resume/report! {:pid 1 :argv [\"pi\"]})"]
           {:extra-env {"OSC7577_TOKEN" "abcdefghijklmnopqrstuvwxyz"}})
        out (loop [acc "" n 0]
              (let [b ((requiring-resolve 'snabb.pty/read) p {:timeout-ms 500})]
                (if (and (seq b) (< n 40)) (recur (str acc (String. ^bytes b "ISO-8859-1")) (inc n)) acc)))]
    ((requiring-resolve 'snabb.pty/close) p)
    (is (str/includes? out "\u001b]7577;pid=1:time=") out)))

(deftest a-launcher-skips-other-launchers
  (let [d (babashka.fs/create-temp-dir)
        mk (fn [dir body] (babashka.fs/create-dirs dir)
             (let [f (str dir "/jjui")] (spit f body) (babashka.fs/set-posix-file-permissions f "rwx------") f))
        self (mk (str d "/a") "#!/usr/bin/env snabb\n(resume/program \"jjui\" *file*)\n")
        _ (mk (str d "/b") "#!/usr/bin/env snabb\n(resume/program \"jjui\" *file*)\n")
        real (mk (str d "/c") "\u007fELF not a launcher")]
    (is (= real (resume/program "jjui" self (str d "/a:" d "/b:" d "/c"))))
    (babashka.fs/delete-tree d)))

(defn- sha [^String s]
  (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8")))))
(defn- unb64 [s] (String. (.decode (Base64/getDecoder) ^String s) "UTF-8"))
(defn- verify [seq tok]
  (let [[_ body mac] (re-matches #"(?s)\u001b]7577;(.*):mac=([0-9a-f]{64})\u001b\\" seq)
        pairs (when body (into {} (map #(str/split % #"=" 2)) (str/split body #":")))]
    (when (and body (= mac (sha (str body ":" tok))))
      (if (= "1" (pairs "clear"))
        {:pid (parse-long (pairs "pid")) :time (parse-long (pairs "time")) :clear true}
        {:pid (parse-long (pairs "pid")) :time (parse-long (pairs "time"))
         :argv (mapv unb64 (str/split (pairs "argv") #"," -1))
         :cwd (some-> (pairs "cwd") unb64)}))))

(defn- safe-text? [s]
  (and (string? s)
       (every? #(let [c (int %)] (and (>= c 0x20) (not (<= 0x7f c 0x9f)))) s)))

(defn- expected-ok?
  [{:keys [pid time argv cwd clear]}]
  (and (pos-int? pid)
       (pos-int? time)
       (if clear
         true
         (let [[prog] argv]
           (and (seq argv) (<= (count argv) 64)
                (not (str/blank? prog))
                (not (str/starts-with? prog "-"))
                (or (not (str/includes? prog "/")) (str/starts-with? prog "/"))
                (every? safe-text? argv)
                (or (nil? cwd) (and (safe-text? cwd) (str/starts-with? cwd "/"))))))))

(defn- expected-byte-len
  [{:keys [pid time argv cwd clear]}]
  (let [b64 #(.encodeToString (Base64/getEncoder) (.getBytes ^String % "UTF-8"))
        body (if clear
               (str "pid=" pid ":time=" time ":clear=1")
               (str "pid=" pid ":time=" time ":argv=" (str/join "," (map b64 argv))
                    (when cwd (str ":cwd=" (b64 cwd)))))]
    (+ (count (.getBytes (str "\u001b]7577;" body ":mac=") "UTF-8")) 64 2)))

(def gen-token
  (gen/fmap str/join
            (gen/vector (gen/elements (seq "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-")) 22 64)))

(def gen-text
  (gen/frequency
   [[7 (gen/fmap str/join (gen/vector (gen/frequency [[8 gen/char-alphanumeric]
                                                      [2 (gen/elements [\space \- \/ \. \: \; \, \= \$ \é \u202e \u4e2d \n \u0085])]])
                                      0 30))]
    [1 (gen/return (apply str (repeat 1700 "x")))]]))

(def gen-report
  (gen/hash-map
   :pid (gen/frequency [[6 (gen/choose 1 4194304)] [1 (gen/elements [0 -1])]])
   :time (gen/frequency [[8 (gen/choose 1 2000000000)] [1 (gen/return 0)]])
   :clear (gen/frequency [[5 (gen/return false)] [1 (gen/return true)]])
   :argv (gen/vector gen-text 1 8)
   :cwd (gen/one-of [(gen/return nil)
                     (gen/fmap #(str "/" %) gen-text)
                     (gen/elements ["rel/path" "/ok\nbad"])])))

(deftest any-report-kaj-gets-is-the-command-that-was-asked-for
  (let [replay (some-> (System/getenv "PROP_SEED") parse-long)
        seed (or replay (System/currentTimeMillis))
        seen (atom #{})
        r (tc/quick-check 350
            (prop/for-all [report gen-report
                           tok gen-token]
              (let [s (resume/sequence-for report tok)
                    struct-ok? (expected-ok? report)
                    oversize? (and struct-ok? (> (expected-byte-len report) 2048))
                    ok? (and struct-ok? (not oversize?))
                    other-tok (str (if (= \a (first tok)) \b \a) (subs tok 1))
                    expected-val (if (:clear report)
                                   (select-keys report [:pid :time :clear])
                                   (select-keys report [:pid :time :argv :cwd]))]
                (when (and s (:clear report)) (swap! seen conj :accepted-clear))
                (when (and s (not (:clear report))) (swap! seen conj :accepted-argv))
                (when (<= (:pid report) 0) (swap! seen conj :bad-pid))
                (when (and (string? (:cwd report)) (not (str/starts-with? (:cwd report) "/"))) (swap! seen conj :bad-cwd))
                (when (and (not (:clear report)) (some #(not (safe-text? %)) (:argv report))) (swap! seen conj :bad-ctrl))
                (when oversize? (swap! seen conj :oversize))
                (if s
                  (and ok?
                       (= expected-val (verify s tok))
                       (nil? (verify s other-tok))
                       (<= (count (.getBytes ^String s "UTF-8")) 2048))
                  (not ok?))))
            :seed seed)]
    (is (:pass? r) (str (pr-str (select-keys r [:seed :shrunk])) "\nReplay: PROP_SEED=" (:seed r)))
    (when (and (:pass? r) (not replay))
      (is (= #{:accepted-clear :accepted-argv :bad-pid :bad-cwd :bad-ctrl :oversize} @seen)
          (str "missing reach: " (pr-str (vec (remove @seen #{:accepted-clear :accepted-argv :bad-pid :bad-cwd :bad-ctrl :oversize}))))))))
