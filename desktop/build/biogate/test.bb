#!/usr/bin/env snabb
;; End-to-end integration tests for biogate daemon:
;; - Ephemeral Ed25519 pubkey publication
;; - 500ms settle-before-arm tap-ambush rejection (<500ms MATCH refused!)
;; - Valid MATCH after >=500ms mints 192-byte CapTokenV1
;; - SAO channel receives HELLO + SHOW + RESULT
;; - Root-owned WebAuthn approval page served on loopback
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(load-file (str (fs/parent (fs/canonicalize *file*)) "/built.clj"))
(def bin (biogate.built/binary))
(def uid (str/trim (:out (p/sh "id" "-u"))))
(def failures (atom 0))

(defn check [name ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") name (when (and detail (not ok)) (str " - " detail))))
  ok)

(defn eventually [f]
  (loop [n 0]
    (cond (f) true
          (< n 60) (do (Thread/sleep 50) (recur (inc n)))
          :else false)))

(defn start-mock-sensor! [sock-path delay-ms reply]
  (let [srv (java.nio.channels.ServerSocketChannel/open java.net.StandardProtocolFamily/UNIX)
        received (atom [])]
    (fs/delete-if-exists sock-path)
    (.bind srv (java.net.UnixDomainSocketAddress/of sock-path))
    (future
      (try
        (loop []
          (let [ch (.accept srv)]
            (try
              (let [buf (java.nio.ByteBuffer/allocate 512)
                    n (.read ch buf)
                    line (str/trim (String. (.array buf) 0 (max n 0)))]
                (swap! received conj line)
                (when (pos? delay-ms) (Thread/sleep delay-ms))
                (.write ch (java.nio.ByteBuffer/wrap (.getBytes (str reply "\n")))))
              (finally (.close ch))))
          (recur))
        (catch Exception _ nil)))
    {:server srv :received received}))

(let [tmp (str (fs/create-temp-dir {:prefix "biogate-test-"}))
      run-dir (str tmp "/run")
      mock-fast (str tmp "/mock-fast.sock")
      mock-ok (str tmp "/mock-ok.sock")
      s1 (start-mock-sensor! mock-fast 50 "MATCH")
      s2 (start-mock-sensor! mock-ok 600 "MATCH")]
  (try
    ;; 1. Tap-ambush test: MATCH arriving 50ms after prompt MUST be rejected by 500ms settle guard.
    (let [d1 (p/process {:err :string :out :string}
                        bin "daemon" "--run-dir" run-dir "--uid" uid
                        "--mock-sensor" mock-fast "--boot-pw-cleared"
                        "--webauthn-port" "18767")]
      (try
        (check "daemon publishes pubkey and sockets"
               (eventually #(and (fs/exists? (str run-dir "/pubkey"))
                                 (fs/exists? (str run-dir "/req.sock"))
                                 (fs/exists? (str run-dir "/sao.sock")))))
        (let [pk-text (str/trim (slurp (str run-dir "/pubkey")))]
          (check "pubkey is 64-hex + boot-gen"
                 (boolean (re-matches #"[0-9a-f]{64} [0-9a-f]{16}" pk-text))
                 pk-text))
        ;; Connect SAO listener
        (let [sao-ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of (str run-dir "/sao.sock")))
              sao-buf (java.nio.ByteBuffer/allocate 1024)
              n (.read sao-ch sao-buf)
              hello (String. (.array sao-buf) 0 (max n 0))]
          (try
            (check "SAO receives HELLO with per-boot trust phrase"
                   (str/starts-with? hello "HELLO ")
                   hello)
            (let [r (p/sh bin "request" "--socket" (str run-dir "/req.sock")
                          "--action" "root_reboot" "--args" "reboot")]
              (check "tap-ambush (50ms MATCH) is rejected by 500ms settle guard"
                     (not (zero? (:exit r)))
                     (str (:out r) (:err r))))
            (let [h (p/sh "curl" "-fsS" "http://127.0.0.1:18767/approve/test123")]
              (check "root-owned WebAuthn approval HTML served on loopback"
                     (and (zero? (:exit h)) (str/includes? (:out h) "navigator.credentials.get"))
                     (:err h)))
            (finally (.close sao-ch))))
        (finally
          (p/destroy-tree d1))))

    ;; 2. Valid prompt: MATCH arriving after 600ms succeeds and mints 384-hex CapTokenV1.
    (fs/delete-tree run-dir)
    (let [d2 (p/process {:err :string :out :string}
                        bin "daemon" "--run-dir" run-dir "--uid" uid
                        "--mock-sensor" mock-ok "--boot-pw-cleared")]
      (try
        (check "second daemon starts cleanly"
               (eventually #(fs/exists? (str run-dir "/req.sock"))))
        (let [r (p/sh bin "request" "--socket" (str run-dir "/req.sock")
                      "--action" "root_reboot" "--args" "reboot")
              tok (str/trim (:out r))]
          (check "valid MATCH after 600ms mints 384-hex CapTokenV1"
                 (and (zero? (:exit r)) (= 384 (count tok)) (boolean (re-matches #"[0-9a-f]{384}" tok)))
                 (str "exit=" (:exit r) " out=" tok " err=" (:err r))))
        (let [st (p/sh bin "status" "--run-dir" run-dir)]
          (check "biogate status reports pubkey_ready=true"
                 (and (zero? (:exit st)) (str/includes? (:out st) "pubkey_ready=true"))
                 (:out st)))
        (finally
          (p/destroy-tree d2))))
    (finally
      (.close (:server s1))
      (.close (:server s2))
      (fs/delete-tree tmp))))

(println (if (zero? @failures) "biogate: all passed" (str "biogate: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
