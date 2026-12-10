#!/usr/bin/env snabb
;; Live check (T296): every SSH and TLS endpoint we run, and the ones we depend
;; on that offer it, negotiates a hybrid post-quantum key exchange; Tailscale is
;; new enough for ML-KEM in WireGuard. It only performs handshakes: no logins,
;; no writes. docs/post-quantum.html explains each row.
;;
;;   bb desktop/build/pq/check.bb          probe everything, exit 1 on a classical row
;;   bb desktop/build/pq/check.bb --list   print the probes only
(require '[babashka.process :as p]
         '[clojure.string :as str])

(def tailnet "tailbf68ad.ts.net")
(def builder (str "guix-builder." tailnet))
(def laptop (str "asahi-guix." tailnet))
(def min-tailscale [1 106 3])

(def ssh-probes
  ;; [label host port]: KEX is settled before authentication, so a refused login still tells.
  [["laptop sshd" "localhost" 22]
   ["builder OpenSSH" builder 2222]
   ["builder Tailscale SSH" builder 22]
   ["GitHub git over SSH" "github.com" 22]])

(def tls-probes
  ;; [label host:port expect-pq?]
  [["varv web (tailscale serve)" (str laptop ":8443") true]
   ["system-design-prep" (str laptop ":8444") true]
   ["Socratic" (str laptop ":8445") true]
   ["Rex phone API" (str "rex." tailnet ":443") true]
   ["reader (builder)" (str builder ":443") true]
   ["second-brain (builder)" (str builder ":8443") true]
   ["personal site (GitHub Pages)" "doueng.github.io:443" true]
   ["Guix substitutes (bordeaux)" "bordeaux.guix.gnu.org:443" true]
   ["Guix substitutes (ci)" "ci.guix.gnu.org:443" true]
   ["Guix channel (codeberg)" "codeberg.org:443" true]
   ;; github.com still offers only X25519 (upstream); listed so a change shows.
   ["github.com web/API" "github.com:443" false]])

(defn run [& args]
  (apply p/shell {:out :string :err :string :continue true :in ""} args))

(defn ssh-handshake
  "The KEX and host key algorithm ssh negotiates with HOST:PORT, after EXTRA options."
  [host port & extra]
  (let [{:keys [out err]} (apply run "timeout" "25" "ssh" "-vv" "-p" (str port)
                                 "-o" "BatchMode=yes" "-o" "ConnectTimeout=10"
                                 "-o" "PreferredAuthentications=none"
                                 (concat extra [host "true"]))
        text (str out err)]
    {:kex (second (re-find #"kex: algorithm: (\S+)" text))
     :host-key (second (re-find #"kex: host key algorithm: ([^(\s]\S*)" text))}))

(def mldsa "ssh-mldsa44-ed25519@openssh.com")

(defn ssh-mldsa-offered
  "The host key algorithm HOST:PORT signs with when the client asks only for the
  ML-DSA hybrid; a throwaway known_hosts, so ~/.ssh/known_hosts is untouched."
  [host port]
  (:host-key (ssh-handshake host port "-o" (str "HostKeyAlgorithms=" mldsa)
                            "-o" "UserKnownHostsFile=/dev/null" "-o" "StrictHostKeyChecking=no")))

(def openssl
  (delay (or (some-> (run "bash" "-c" "command -v openssl") :out str/trim not-empty)
             (some-> (run "guix" "build" "openssl") :out str/split-lines
                     (->> (remove #(str/ends-with? % "-doc")) (remove #(str/includes? % "-static")) first)
                     (str "/bin/openssl")))))

(defn tls-group [hostport]
  (let [host (first (str/split hostport #":"))
        {:keys [out err]} (run "timeout" "20" @openssl "s_client" "-brief"
                               "-connect" hostport "-servername" host)
        text (str out err)]
    (or (second (re-find #"Negotiated TLS1.3 group: (\S+)" text))
        (second (re-find #"(?:Peer|Server) Temp Key: ([^,\s]+)" text)))))

(defn curl-kex
  "The key exchange Guix's curl (GnuTLS) gets from Cloudflare's trace page."
  []
  (second (re-find #"kex=(\S+)" (:out (run "curl" "-s" "--max-time" "15" "https://www.cloudflare.com/cdn-cgi/trace")))))

(defn version [s] (mapv parse-long (re-seq #"\d+" (re-find #"\d+\.\d+\.\d+" s))))

(defn tailscale-row []
  (let [v (some-> (run "tailscale" "version") :out str/split-lines first str/trim)
        ok (and v (>= (compare (version v) min-tailscale) 0))]
    {:label "Tailscale WireGuard (laptop)" :got (or v "?")
     :ok ok :want (str ">= " (str/join "." min-tailscale) " for ML-KEM-768")}))

(defn pq? [s] (boolean (and s (re-find #"(?i)mlkem|sntrup" s))))

(defn rows []
  (concat
   (for [[label host port] ssh-probes
         :let [k (:kex (ssh-handshake host port))]]
     {:label label :got (or k "no handshake") :ok (pq? k) :want "mlkem768x25519 or sntrup761x25519"})
   (for [[label host port] [["laptop sshd ML-DSA host key" "localhost" 22]
                            ["builder ML-DSA host key" builder 2222]]
         :let [k (ssh-mldsa-offered host port)]]
     {:label label :got (or k "not offered") :ok (= k mldsa) :want mldsa})
   (for [[label hp expect] tls-probes
         :let [g (tls-group hp)]]
     {:label label :got (or g "no handshake") :want (if expect "X25519MLKEM768" "known classical")
      :ok (if expect (pq? g) (some? g))})
   ;; Guix's GnuTLS lacks leancrypto, so curl and guix substitute/pull offer X25519 only (upstream).
   [(let [k (curl-kex)] {:label "curl / guile-gnutls client" :got (or k "no answer") :want "known classical" :ok (some? k)})
    (tailscale-row)]))

(defn -main [args]
  (if (some #{"--list"} args)
    (do (doseq [[l h p] ssh-probes] (println "ssh" l (str h ":" p)))
        (doseq [[l hp] tls-probes] (println "tls" l hp)))
    (let [rs (doall (pmap identity (rows)))
          bad (remove :ok rs)]
      (doseq [{:keys [label got want ok]} rs]
        (println (if ok "ok  " "FAIL") (format "%-32s %-22s want %s" label got want)))
      (when (seq bad) (System/exit 1)))))

(-main *command-line-args*)
