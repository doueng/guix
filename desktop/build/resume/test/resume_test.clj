(ns resume-test
  "desktop/lib/resume.clj's OSC 7577 reports: the protocol's own examples
  (https://www.superlogical.com/rex/docs/build/program-resume), what it must
  not report, and, for any command, a report Rex can verify and decode back
  to that command."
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
  ;; snabb's spit cannot write to a pty ("write failed: /dev/pts/N"), which
  ;; for a while silently stopped jjui's, the Inbox's and ssh's reports.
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
  ;; Another checkout's copy of desktop/bin/jjui ahead on PATH (a Worker's
  ;; workspace beside ~/.local/bin) would exec this one back, for ever.
  (let [d (babashka.fs/create-temp-dir)
        mk (fn [dir body] (babashka.fs/create-dirs dir)
             (let [f (str dir "/jjui")] (spit f body) (babashka.fs/set-posix-file-permissions f "rwx------") f))
        self (mk (str d "/a") "#!/usr/bin/env snabb\n(resume/program \"jjui\" *file*)\n")
        _ (mk (str d "/b") "#!/usr/bin/env snabb\n(resume/program \"jjui\" *file*)\n")
        real (mk (str d "/c") "\u007fELF not a launcher")]
    (is (= real (resume/program "jjui" self (str d "/a:" d "/b:" d "/c"))))
    (babashka.fs/delete-tree d)))

;; What Rex does with a report: check the mac, then decode each key.
(defn- sha [^String s]
  (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8")))))
(defn- unb64 [s] (String. (.decode (Base64/getDecoder) ^String s) "UTF-8"))
(defn- verify [seq tok]
  (let [[_ body mac] (re-matches #"(?s)\u001b]7577;(.*):mac=([0-9a-f]{64})\u001b\\" seq)
        pairs (into {} (map #(str/split % #"=" 2)) (str/split body #":"))]
    (when (= mac (sha (str body ":" tok)))
      {:pid (parse-long (pairs "pid")) :time (parse-long (pairs "time"))
       :argv (mapv unb64 (str/split (pairs "argv") #"," -1))
       :cwd (some-> (pairs "cwd") unb64)})))

(def gen-text (gen/fmap str/join (gen/vector (gen/frequency [[8 gen/char-alphanumeric] [2 (gen/elements [\space \- \/ \. \: \; \, \= \$ \é \u202e \u4e2d \n \u0085])]]) 0 30)))
(def gen-report
  (gen/hash-map :pid (gen/choose 1 4194304) :time (gen/choose 1 2000000000)
                :argv (gen/vector gen-text 1 8)
                :cwd (gen/one-of [(gen/return nil) (gen/fmap #(str "/" %) gen-text)])))

(deftest any-report-rex-gets-is-the-command-that-was-asked-for
  (let [r (tc/quick-check 300
            (prop/for-all [report gen-report]
              (let [s (resume/sequence-for report token)
                    ok? (and (re-matches #"[^-/\x00-\x1f\x7f-\x9f].*|/.*" (first (:argv report)))
                             (not (re-find #"^[^/].*/" (first (:argv report))))
                             (every? resume/reportable? (:argv report))
                             (or (nil? (:cwd report)) (resume/reportable? (:cwd report))))]
                (if s
                  (and ok? (= (update report :cwd identity) (verify s token)) (nil? (verify s "another-token-of-22chars"))
                       (<= (count (.getBytes ^String s "UTF-8")) 2048))
                  (not ok?))))
            :seed 7577)]
    (is (:pass? r) (pr-str (:shrunk r)))))
