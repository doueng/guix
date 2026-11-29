(ns bbh.frontend-test
  (:require [babashka.fs :as fs]
            [bbh.hermetic :as hermetic]
            [bbh.super.frontend :as frontend]
            [bbh.super.notify :as notify]
            [bbh.sysenv :as sysenv]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]])
  (:import [java.net InetAddress ServerSocket]))

(use-fixtures :once hermetic/own-fixture)

(defn- clean! []
  (fs/delete-if-exists (frontend/override-file))
  (fs/delete-if-exists (frontend/config-file))
  (when (fs/exists? (frontend/tern-dir)) (fs/delete-tree (frontend/tern-dir))))

(deftest the-switch-and-its-order
  (clean!)
  (is (= :emacs (frontend/frontend)) "nothing set: Emacs, as before T258")
  (fs/create-dirs (fs/parent (frontend/config-file)))
  (spit (str (frontend/config-file)) "tern\n")
  (is (= :tern (frontend/frontend)) "Guix Home's file")
  (frontend/set-override! :emacs)
  (is (= :emacs (frontend/frontend)) "bbh frontend emacs wins over Guix Home, as a rollback")
  (frontend/set-override! nil)
  (is (= :tern (frontend/frontend)) "bbh frontend default goes back to it")
  (spit (str (frontend/config-file)) "vim")
  (is (= :emacs (frontend/frontend)) "a name it does not know is not a frontend")
  (let [env (sysenv/getenv)]
    (with-redefs [sysenv/getenv (fn ([] (assoc env "BBH_FRONTEND" "tern")) ([k] (get (assoc env "BBH_FRONTEND" "tern") k)))]
      (is (= :tern (frontend/frontend)) "BBH_FRONTEND first")))
  (is (thrown? Exception (frontend/set-override! :vim)))
  (clean!))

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
  (is (= "ghostty -e env TERN_BBH='goto T12 a3' tern" (frontend/tern-command "goto T12 a3")))
  (is (= "ghostty -e env TERN_BBH='goto T1 rm -rf ' tern" (frontend/tern-command "goto T1'; rm -rf /'")) "nothing can leave the quotes")
  (let [ran (atom [])]
    (with-redefs [notify/run (fn [& args] (swap! ran conj (vec args)) {:exit 0 :out "[]"})]
      (notify/tern-click! {:thread "T5" :ask "a9"}))
    (is (= [["hyprctl" "dispatch" (notify/exec-dispatch "ghostty -e env TERN_BBH='goto T5 a9' tern")]] @ran))))
