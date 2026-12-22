#!/usr/bin/env snabb
;; alice's login shell in the VM: runs desktop/bin/wifi against the real nmcli,
;; NetworkManager and iwd, answering its palettes on a stand-in segel socket and
;; printing results, which reach vm-test.bb by the serial console.
(require '[babashka.fs :as fs] '[babashka.process :as p]
         '[clojure.edn :as edn] '[clojure.string :as str])
(import '[java.net StandardProtocolFamily UnixDomainSocketAddress]
        '[java.nio.channels Channels ServerSocketChannel])

(defn say [& xs] (println (str "WIFI-VM " (str/join " " xs))))
(def failures (atom 0))
(defn check [label ok detail]
  (when-not ok (swap! failures inc))
  (say (if ok "ok  " "FAIL") label (if ok "" (pr-str detail))))

(def dir (str (fs/create-temp-dir {:prefix "wifi-vm-"})))
(def socket (str dir "/segel.sock"))
(def opened (str dir "/opened"))
(def browser (str dir "/browser"))
(spit browser (str "#!/bin/sh\necho \"$1\" >> " opened "\ncurl -sL -m 10 \"$1\" >> " opened "\n"))
(fs/set-posix-file-permissions browser "rwx------")

(def answers (atom []))
(def asked (atom []))
(def shown (atom []))
(defn answer! [form]
  (cond (= :palette (:name form))
        (let [args (:args form)
              [[f] _] (swap-vals! answers #(vec (rest %)))]
          (swap! asked conj args)
          (reset! shown (:entries args))
          {:ok true :value (when f (f))})
        (and (seq? form) (= 'segel.main/update-palette! (first form)))
        (do (reset! shown (second (last form))) true)
        :else true))

(future
  (let [server (ServerSocketChannel/open StandardProtocolFamily/UNIX)]
    (.bind server (UnixDomainSocketAddress/of ^String socket))
    (loop []
      (let [ch (.accept server)]
        (future
          (with-open [ch ch]
            (let [line (.readLine (java.io.BufferedReader. (java.io.InputStreamReader. (Channels/newInputStream ch) "UTF-8")))]
              (.write (Channels/newOutputStream ch) (.getBytes (str (pr-str (answer! (edn/read-string line))) "\n") "UTF-8"))))))
      (recur))))

(defn wifi [& args]
  (p/sh (concat ["snabb" "/repo/desktop/bin/wifi"] args)
        {:continue true :in "" :extra-env {"SEGEL_SOCKET" socket "WIFI_BROWSER" browser "HOME" dir}}))

(defn row
  "Pick the row RE matches, waiting for it as you would when the list is still filling in."
  [re]
  (fn []
    (loop [i 0]
      (or (:value (first (filter #(re-find re (:label %)) @shown)))
          (when (< i 300) (Thread/sleep 200) (recur (inc i))))))) ; test-hygiene: ok, iwd scans on its own clock
(defn typed [s] (fn [] s))

(defn popup
  "Run the popup, giving its palettes ANSWERS in turn; {:out :prompts :opened :left}."
  [& fs]
  (reset! answers (vec fs)) (reset! asked []) (fs/delete-if-exists opened)
  (let [{:keys [out err]} (wifi)]
    {:out out :err err :prompts (mapv :prompt @asked) :rows (map #(map :label (:entries %)) @asked)
     :secret (mapv :secret @asked) :left (count @answers)
     :opened (when (fs/exists? opened) (slurp opened))}))

(def home "Ho:me \\ \"1\" å")
(def cafe "Café Wi-Fi")

(defn listed [] (into {} (for [l (str/split-lines (:out (wifi "list"))) :let [m (edn/read-string l)] :when (map? m)] [(:ssid m) m])))
(defn wait-listed [n]
  (loop [i 0] (let [m (listed)] (if (or (>= (count m) n) (> i 60)) m (do (Thread/sleep 2000) (recur (inc i))))))) ; test-hygiene: ok, iwd scans on its own clock
(defn has? [s & subs] (every? #(str/includes? (str s) %) subs))

(say "START")
(try
  (let [m (wait-listed 3)]
    (say "polkit:" (str/replace (:out (p/sh "nmcli" "-t" "general" "permissions")) "\n" " "))
    (check "the three networks are listed with their kind"
           (= {home [:password false] cafe [:open false] "Dead uplink" [:password true]}
              (update-vals m (juxt :security :saved?))) m))

  (let [r (popup (row #"^Ho:me") (typed "wrong password") (typed "correct horse:1"))]
    (check "a wrong password asks again, the right one connects"
           (and (has? (:out r) (str "Connected to " home)) (= 3 (count (:prompts r))) (= [nil true true] (:secret r))
                (nil? (:opened r))) r))
  (check "it is listed first, connected and saved"
         (let [m (listed)] (= [true true] ((juxt :active? :saved?) (get m home)))) (listed))
  (check "the connection is alice's own"
         (has? (:out (p/sh "nmcli" "-g" "connection.permissions" "connection" "show" home)) "alice")
         (p/sh "nmcli" "connection" "show"))

  (let [r (popup (row #"^Café"))]
    (check "an open network with a portal connects without a password and opens its login page"
           (and (has? (:out r) "wants you to sign in") (has? (:opened r) "http://www.neverssl.com" "CAFE LOGIN PAGE")) r))
  (p/sh "curl" "-s" "http://10.2.0.1/accept")
  (let [r (popup (row #"^● Café"))]
    (check "once signed in, picking it again finds the internet and opens nothing"
           (and (has? (:out r) (str "Connected to " cafe)) (nil? (:opened r))) r))

  (let [r (popup (row #"^Ho:me"))]
    (check "a saved network connects without asking"
           (and (has? (:out r) (str "Connected to " home)) (= 1 (count (:prompts r)))) r))

  (p/sh "curl" "-s" "http://10.1.0.1/change-password")
  (popup (row #"Disconnect"))
  (wait-listed 3)
  (let [r (popup (row #"^Ho:me") (typed "changed since"))]
    (check "a saved network whose password changed asks for the new one"
           (and (has? (:out r) (str "Connected to " home)) (= 2 (count (:prompts r)))) r))

  (let [r (popup (row #"^Dead"))]
    (check "a network saved for all users connects without an admin, and says it leads nowhere"
           (and (has? (:out r) "but no internet") (= 1 (count (:prompts r)))) r))

  (let [r (popup (row #"Turn Wi-Fi off"))
        off (listed)
        ;; It may have joined by itself before the pick.
        r2 (popup (row #"Turn Wi-Fi on") (row #"^(● )?Ho:me"))]
    (check "Wi-Fi turns off and on, and the list that follows has networks to join"
           (and (empty? off) (has? (:out r2) (str "Connected to " home))) [r off r2]))
  (catch Exception e (swap! failures inc) (say "FAIL threw" (pr-str (ex-message e)))))

(say "DONE" @failures)
@(promise)
