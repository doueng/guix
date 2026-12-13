#!/usr/bin/env snabb
;; The laptop's inbound firewall (T457): modules/engstrand/system/firewall-ipv{4,6}.rules,
;; loaded by the familiar-firewall service (modules/engstrand/system/firewall.scm).
;;
;;   snabb desktop/build/firewall/firewall.bb test
;;     Unprivileged: in a user and network namespace, a veth pair named wlan0 and one
;;     named tailscale0 face a second namespace. It loads the rules the way the
;;     service does, probes from outside and unloads them again.
;;   sudo setsid -f snabb desktop/build/firewall/firewall.bb trial [SECONDS]
;;     On the real host: load the rules, wait SECONDS (default 300), unload them.
;;     A reboot unloads them too. Refuses while the service already holds them.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])
(import '[java.net Socket ServerSocket InetSocketAddress])

(def here (fs/parent (fs/absolutize *file*)))
(def rules-dir (fs/path here ".." ".." ".." "modules" "engstrand" "system"))
(def chain "familiar-input")
(def families
  [{:name "ipv4" :iptables "iptables" :rules (str (fs/normalize (fs/path rules-dir "firewall-ipv4.rules")))}
   {:name "ipv6" :iptables "ip6tables" :rules (str (fs/normalize (fs/path rules-dir "firewall-ipv6.rules")))}])

(defn sbin []
  (or (System/getenv "IPTABLES_SBIN")
      (str (str/trim (:out (p/sh "guix" "build" "iptables"))) "/sbin")))

(defn run [& args] (apply p/sh args))
(defn ok? [& args] (zero? (:exit (apply run args))))

;; The same steps as firewall.scm's start and stop.
(defn load! [bin]
  (doseq [{:keys [iptables rules]} families]
    (let [t (str bin "/" iptables)]
      (let [r (run (str t "-restore") "-w" "--noflush" rules)]
        (when-not (zero? (:exit r)) (throw (ex-info (str iptables "-restore failed: " (:err r)) {}))))
      (when-not (ok? t "-w" "-C" "INPUT" "-j" chain)
        (run t "-w" "-A" "INPUT" "-j" chain)))))

(defn unload! [bin]
  (doseq [{:keys [iptables]} families]
    (let [t (str bin "/" iptables)]
      (while (ok? t "-w" "-D" "INPUT" "-j" chain))
      (run t "-w" "-F" chain)
      (run t "-w" "-X" chain))))

;; ---- probes, run inside a namespace by a fresh snabb

(defn tcp-open? [host port]
  (try (with-open [s (Socket.)] (.connect s (InetSocketAddress. ^String host (int port)) 700) true)
       (catch Exception _ false)))

;; Babashka has no UDP sockets; Guile does.
(defn udp-echoes? [host port]
  (= "true" (str/trim (:out (run "guile" "-c"
                             (str "(use-modules (rnrs bytevectors)) (let* ((fam (if (string-index " (pr-str host) " #\\:) AF_INET6 AF_INET)) (s (socket fam SOCK_DGRAM 0)))
            (sendto s (string->utf8 \"ping\") (make-socket-address fam (inet-pton fam " (pr-str host) ") " port "))
            (display (if (null? (car (select (list s) '() '() 0 700000))) \"false\" \"true\")))"))))))

(defn serve-tcp! [host port]
  (let [ss (ServerSocket.)]
    (.bind ss (InetSocketAddress. ^String host (int port)))
    (future (while true (try (.close (.accept ss)) (catch Exception _))))))

(defn serve-udp! [port]
  (p/process ["guile" "-c"
              (str "(use-modules (rnrs bytevectors))
                    (let ((s (socket AF_INET6 SOCK_DGRAM 0)) (buf (make-bytevector 64)))
                      (bind s AF_INET6 (inet-pton AF_INET6 \"::\") " port ")
                      (let loop ()
                        (let ((r (recvfrom! s buf)))
                          (sendto s buf (cdr r) 0 (car r)))
                        (loop)))")]))

;; ---- test

(def failures (atom 0))
(defn check! [pass? what]
  (println (str (if pass? "  ok   " "  FAIL ") what))
  (when-not pass? (swap! failures inc)))

(def snabb (str (fs/which "snabb")))

(defn in-outside [pid form]
  (-> (run "nsenter" "-t" (str pid) "-n" snabb "-cp" "" "-e"
           (str "(load-file " (pr-str (str (fs/absolutize *file*))) ") " (pr-str form)))
      :out str/trim))

(defn probe [pid kind host port]
  (= "true" (in-outside pid (list 'firewall-probe kind host port))))

(defn firewall-probe [kind host port]
  (println (case kind :tcp (tcp-open? host port) :udp (udp-echoes? host port)
                 :ping (ok? (if (str/includes? host ":") "ping6" "ping") "-c1" "-w1" host))))

(defn ip! [& args] (let [r (apply run "ip" args)] (when-not (zero? (:exit r)) (throw (ex-info (str "ip " (str/join " " args) ": " (:err r)) {})))))

(defn inside-test [bin]
  ;; We are root of a fresh user and network namespace.  The outside peer gets its own netns.
  (let [peer (p/process ["unshare" "-n" "sleep" "120"])
        pid (.pid (:proc peer))
        out (fn [& args] (let [r (apply run "nsenter" "-t" (str pid) "-n" "ip" args)]
                           (when-not (zero? (:exit r)) (throw (ex-info (str "outside ip " args ": " (:err r)) {})))))]
    (Thread/sleep 200)
    (ip! "link" "set" "lo" "up")
    (doseq [[here there v4 v6] [["wlan0" "w0" "192.168.50" "fd50"] ["tailscale0" "t0" "100.100.0" "fd7a"]]]
      (ip! "link" "add" here "type" "veth" "peer" "name" there "netns" (str pid))
      (ip! "addr" "add" (str v4 ".1/24") "dev" here)
      (ip! "-6" "addr" "add" (str v6 "::1/64") "dev" here "nodad")
      (ip! "link" "set" here "up")
      (out "addr" "add" (str v4 ".2/24") "dev" there)
      (out "-6" "addr" "add" (str v6 "::2/64") "dev" there "nodad")
      (out "link" "set" there "up"))
    (out "link" "set" "lo" "up")
    (serve-tcp! "::" 22)
    (serve-udp! 41641)
    (serve-udp! 9999)
    ;; An outside server the laptop dials, for return traffic.
    (p/process ["nsenter" "-t" (str pid) "-n" snabb "-e"
                (str "(let [s (java.net.ServerSocket.)] (.bind s (java.net.InetSocketAddress. \"::\" 8000)) (while true (.close (.accept s))))")])
    (Thread/sleep 1500)
    (let [wlan ["192.168.50.1" "fd50::1"] ts ["100.100.0.1" "fd7a::1"]
          ;; [what passes? description]; with the rules loaded, pass? must hold.
          cases (concat
                 (for [h wlan
                       c [[#(probe pid :tcp h 22) false "ssh on wlan0 "]
                          [#(probe pid :udp h 9999) false "other udp on wlan0 "]
                          [#(probe pid :udp h 41641) true "tailscale udp 41641 on wlan0 "]
                          [#(probe pid :ping h 0) true "ping and neighbour discovery on wlan0 "]]]
                   (update c 2 str h))
                 (for [h ts] [#(probe pid :tcp h 22) true (str "ssh on tailscale0 " h)])
                 (for [h ["192.168.50.2" "fd50::2"]] [#(tcp-open? h 8000) true (str "replies to the laptop dialling out to " h)]))
          expect (fn [label]
                   (doseq [[f pass? what] cases]
                     (check! (= pass? (f)) (str label what (if pass? " passes" " is dropped")))))]
      ;; Every probe passes without the rules, so a drop below is the rules' doing.
      (doseq [[f _ what] cases] (check! (f) (str "without the rules, " what " passes")))
      (load! bin)
      (expect "")
      (load! bin)
      (doseq [{:keys [iptables]} families]
        (let [rules (:out (run (str bin "/" iptables) "-w" "-S" "INPUT"))]
          (check! (= 1 (count (re-seq (re-pattern (str "-j " chain)) rules)))
                  (str "loading twice leaves one " iptables " jump"))))
      (expect "reloaded: ")
      (unload! bin)
      (check! (probe pid :tcp (first wlan) 22) "after unload, ssh on wlan0 answers again")
      (check! (not (ok? (str bin "/iptables") "-w" "-L" chain)) "after unload, the chain is gone"))
    (p/destroy-tree peer)
    (println (if (zero? @failures) "firewall: all checks passed" (str "firewall: " @failures " FAILED")))
    (System/exit (if (zero? @failures) 0 1))))

(defn test! []
  (let [bin (sbin)
        lock (str (fs/create-temp-file {:prefix "xtables-" :suffix ".lock"}))
        r @(p/process ["unshare" "-rn" snabb (str (fs/absolutize *file*)) "inside-test" bin]
                      {:inherit true :extra-env {"XTABLES_LOCKFILE" lock
                                                  "PATH" (str bin ":" (System/getenv "PATH"))}})]
    (fs/delete-if-exists lock)
    (System/exit (:exit r))))

(defn held-by-service? [bin]
  (ok? (str bin "/iptables") "-w" "-C" "INPUT" "-j" chain))

(defn trial! [seconds]
  (let [bin (sbin)]
    (when (held-by-service? bin)
      (binding [*out* *err*] (println "The firewall is already loaded (familiar-firewall?); not trialling."))
      (System/exit 1))
    (load! bin)
    (println (str "Loaded; unloading in " seconds " s. Probe from outside and over Tailscale now."))
    (try (Thread/sleep (* 1000 seconds))
         (finally (unload! bin) (println "Unloaded.")))))

(when (= *file* (System/getProperty "babashka.file"))
  (let [[cmd arg] *command-line-args*]
    (case cmd
      "test" (test!)
      "inside-test" (inside-test arg)
      "trial" (trial! (parse-long (or arg "300")))
      (do (println "usage: firewall.bb test | trial [SECONDS]") (System/exit 2)))))
