(ns varv.frontend-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [varv.hermetic :as hermetic]
            [varv.props :as props]
            [varv.super.frontend :as frontend]
            [varv.super.notify :as notify]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]])
  (:import [java.net InetAddress ServerSocket]))

(use-fixtures :once hermetic/own-fixture)

(defn- clean! []
  (when (fs/exists? (frontend/tern-dir)) (fs/delete-tree (frontend/tern-dir))))

(deftest a-click-reaches-the-running-tern
  (clean!)
  (let [server (ServerSocket. 0 50 (InetAddress/getByName "127.0.0.1"))
        port (.getLocalPort server)
        got (future (with-open [c (.accept server)]
                      (let [in (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream c)))]
                        (loop [ls []] (let [l (.readLine in)] (if (= "" l) (let [n (some #(some-> (re-find #"Content-Length: (\d+)" %) second parse-long) ls) b (char-array n)] (.read in b 0 n) (String. b)) (recur (conj ls l))))))))]
    (fs/create-dirs (frontend/tern-dir))
    (spit (str (fs/path (frontend/tern-dir) (str port))) (pr-str {:port port :tty "/dev/pts/77"}))
    (spit (str (fs/path (frontend/tern-dir) "1")) (pr-str {:port 1 :tty "/dev/pts/1"}))
    (fs/set-last-modified-time (fs/path (frontend/tern-dir) "1") (fs/millis->file-time (- (System/currentTimeMillis) 60000)))
    (is (= "/dev/pts/77" (:tty (frontend/tern-goto! "T12" "a3"))))
    (is (= "goto T12 a3" (deref got 3000 :timeout)))
    (.close server)
    (testing "a Tern that went away is forgotten, and then none is found"
      (is (nil? (frontend/tern-goto! "T12" nil)))
      (is (empty? (frontend/tern-views)))))
  (clean!))

(deftest with-no-tern-running-a-click-opens-one
  (clean!)
  (let [ran (atom [])]
    (with-redefs [notify/run (fn [& args] (swap! ran conj (vec args)) {:exit 0 :out "[]"})]
      (notify/click! {:thread "T5" :ask "a9"}))
    (is (= [["segel" "ctl" (notify/spawn-form "kaj ctl tab.new --env 'TERN_VARV=goto T5 a9' -- tern")]] @ran))))

(def ^:private gen-view
  "Views as click! makes them, and text with what a shell acts on mixed in."
  (gen/one-of
   [(gen/let [t (gen/choose 1 9999) a (gen/one-of [(gen/return nil) (gen/choose 1 999)])]
      (str "goto T" t (when a (str " a" a))))
    (gen/fmap str/join
              (gen/vector (gen/one-of [(gen/elements ["'" "\"" "$(" "`" ")" ";" "&" "|" ">" "\\" "\n" "\0" "\r" "*" "~" "=" "--" " " "å" "touch x"])
                                       gen/string-alphanumeric])
                          0 12))]))

(deftest a-shell-runs-tern-command-as-one-kaj-call
  (let [dir (str (fs/create-temp-dir {:prefix "tern-command"}))
        bin (str (fs/create-dirs (fs/path dir "bin")))
        cwd (str (fs/create-dirs (fs/path dir "cwd")))]
    (try
      (spit (str (fs/path bin "kaj")) "#!/bin/sh\nprintf '%s\\0' \"$@\"\n")
      (fs/set-posix-file-permissions (fs/path bin "kaj") "rwx------")
      (props/check "tern-command" 120
        (prop/for-all [view gen-view]
          (let [clicked? (re-matches #"goto T\d+( a\d+)?" view)
                {:keys [out err]} (p/sh {:dir cwd :extra-env {"PATH" (str bin ":" (System/getenv "PATH"))}}
                                        "sh" "-c" (frontend/tern-command view))
                argv (str/split out #"\u0000" -1)
                value (get argv 3 "")]
            (props/reached! :clicked clicked?)
            (props/reached! :quote (str/includes? view "'"))
            (and (= ["ctl" "tab.new" "--env" value "--" "tern" ""] argv)
                 (str/starts-with? value "TERN_VARV=")
                 (or (not clicked?) (= (str "TERN_VARV=" view) value))
                 (= "" err)
                 (empty? (fs/list-dir cwd)))))
        :reach #{:clicked :quote})
      (finally (fs/delete-tree dir)))))
