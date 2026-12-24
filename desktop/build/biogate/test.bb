#!/usr/bin/env snabb
;; End-to-end integration tests for biogate, cap-execd, bio-ssh-agent, and root-helper v2:
;; - Ephemeral Ed25519 pubkey publication & SAO HELLO trust phrase
;; - SAO slot: a live holder keeps it (rivals refused), it frees on disconnect, and
;;   --sao-exe admits only what its pinned path points to, following a repoint
;; - SAO session property: random op sequences (chunked writes, 256+ byte unterminated
;;   floods then close, close with unread SHOW/RESULT lines, rivals, repins) agree
;;   with a slot model; BIOGATE_SAO_SEED replays a run
;; - 500ms settle-before-arm tap-ambush rejection (<500ms MATCH refused!)
;; - Valid MATCH after >=500ms mints 192-byte CapTokenV1 bound to this process's pid+starttime+exe
;; - Root-owned WebAuthn approval HTML served on loopback
;; - Phone approval: with no Touch ID sensor, laptop-only actions are refused without being
;;   offered to an enrolled phone, and the rest are offered (policy.edn decides where it has a rule)
;; - cap-execd: valid token executes once, replay refused ("nonce replayed"), wrong args refused
;; - root-helper v2: unauthenticated reboot & requests/reboot refused; CapTokenV1 succeeds once, replay refused
;; - Spejare's cua_ actions, through varv's client and policy.edn: the prompt has the rule's
;;   risk and shows whole or visibly cut values, the token binds action and args
;; - Roles: bio-ssh-agent's uid can ask biogate for signatures only, and another uid for nothing
;; - bio-ssh-agent: refuses to start without a key, keeps one identity across init and restart,
;;   and signs for the real jj, ssh-keygen and ssh one prompt at a time; a declined prompt
;;   signs nothing, an unknown blob is refused, a silent client holds nobody else up, and a
;;   client of another uid gets nothing
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.string :as str]
         '[clojure.test.check :as tc]
         '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])

(load-file (str (fs/parent (fs/canonicalize *file*)) "/built.clj"))
(def biogate-dir (str (fs/parent (fs/canonicalize *file*))))
(classpath/add-classpath (str biogate-dir "/../../lib"))
(classpath/add-classpath (str biogate-dir "/../../../projects/varv/src"))
(require '[test-env :as te] '[varv.biogate :as client])
(def web-port (te/free-port))
(def web (str "http://127.0.0.1:" web-port))
(def bin (biogate.built/binary))
(def cap-execd-bin (str biogate-dir "/zig-out/bin/cap-execd"))
(def ssh-agent-bin (str biogate-dir "/zig-out/bin/bio-ssh-agent"))
(load-file (str biogate-dir "/../root-helper/built.clj"))
(def root-helper-bin (root-helper.built/binary))

(def uid (str/trim (:out (p/sh "id" "-u"))))
(def other-uid (str (inc (parse-long uid))))
(def failures (atom 0))

(defn check [name ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") name (when (and detail (not ok)) (str " - " detail))))
  ok)

(defn hex-encode [^String s]
  (apply str (map #(format "%02x" (bit-and % 0xff)) (.getBytes s "UTF-8"))))

(defn unix-ask [sock-path line]
  (let [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of sock-path))]
    (try
      (.write ch (java.nio.ByteBuffer/wrap (.getBytes (str line "\n") "UTF-8")))
      (let [buf (java.nio.ByteBuffer/allocate 1024)
            n (.read ch buf)]
        (str/trim (String. (.array buf) 0 (max n 0) "UTF-8")))
      (finally (.close ch)))))

(defn req-token [biogate-sock action args-str]
  (let [resp (unix-ask biogate-sock (str "REQ " action " 15 " (hex-encode args-str)))]
    (when (str/starts-with? resp "OK ")
      (subs resp 3))))

(defn sao-hello
  "Connect to SAO-PATH and return the HELLO line, or :eof when biogate closes the
  connection without one (a refused peer)."
  [sao-path]
  (with-open [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of sao-path))]
    (let [buf (java.nio.ByteBuffer/allocate 256)
          n (.read ch buf)]
      (if (pos? n) (String. (.array buf) 0 n "UTF-8") :eof))))

(defn sao-first-bytes
  "What biogate first sends on CH within MS: the text, :eof when it closes the
  connection (a refused peer), or :timeout. A wedged daemon must fail the check,
  not hang it."
  [ch ms]
  (deref (future (try (let [buf (java.nio.ByteBuffer/allocate 256)
                            n (.read ch buf)]
                        (if (pos? n) (String. (.array buf) 0 n "UTF-8") :eof))
                      (catch java.io.IOException _ :eof)))
         ms :timeout))

(def probe-ms
  "With a pin set, biogate hashes each peer's executable (here the ~100 MB snabb
  binary), so a connect can take seconds on a loaded machine; a wedged slot
  never answers."
  60000)

(defn hello-text? [x] (and (string? x) (str/starts-with? x "HELLO ")))

(defn sao-open [sao-path]
  (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of sao-path)))

(defn write-quietly
  "Write BS to CH; false when biogate has already closed it (an evicted holder)."
  [ch ^bytes bs]
  (try (let [b (java.nio.ByteBuffer/wrap bs)]
         (while (.hasRemaining b) (.write ch b)))
       true
       (catch java.io.IOException _ false)))

(defn line-after
  "Bytes since the last newline once BS follow a partial line of N bytes, and
  whether some line reached rx-cap (256) on the way: biogate must evict then."
  [n ^bytes bs]
  (reduce (fn [[n over] b] (if (= b 10) [0 over] [(inc n) (or over (>= (inc n) 256))]))
          [n false] bs))

;; Ops for one session trial. Byte content leans on what biogate parses (CANCEL
;; lines, \r) but any byte may appear; :flood is a newline-free run past rx-cap,
;; :hold-flood takes the slot first, and :flood-close is the shape that once
;; wedged the slot: flood, then close.
(def gen-chunks
  (gen/vector (gen/fmap byte-array
                        (gen/vector (gen/frequency [[8 (gen/elements (map int "CANCEL 0123456789abc\r"))]
                                                    [2 (gen/return 10)]
                                                    [1 gen/byte]])
                                    1 96))
              1 6))
;; Mostly past rx-cap; a quarter stop just short of it, which must not evict.
(def gen-flood (gen/tuple (gen/frequency [[3 (gen/choose 256 700)] [1 (gen/choose 200 255)]])
                          (gen/vector (gen/choose 1 300) 1 5)))
(def gen-sao-op
  (gen/frequency [[4 (gen/fmap (fn [r] [:connect r]) gen/boolean)]
                  [4 (gen/fmap (fn [c] [:send c]) gen-chunks)]
                  [2 (gen/fmap (fn [f] (into [:flood] f)) gen-flood)]
                  [2 (gen/fmap (fn [f] (into [:hold-flood] f)) gen-flood)]
                  [2 (gen/fmap (fn [f] (into [:flood-close] f)) gen-flood)]
                  [1 (gen/return [:show])]
                  [2 (gen/return [:close])]]))

(defn flood-bytes [n sizes]
  (let [all (byte-array n (byte (int \x)))]
    (loop [off 0 [s & more] (cycle sizes) out []]
      (if (>= off n) out
          (let [k (min s (- n off))]
            (recur (+ off k) more (conj out (java.util.Arrays/copyOfRange all off (+ off k)))))))))

(defn sao-step
  "Run OP against the daemon behind SAO-PATH and REQ-PATH, starting from model M
  ({:ch holder channel, :live? biogate should still hold it, :line partial line
  length, :unread? biogate wrote lines it never read, :overflow? some line hit
  rx-cap}). Returns [m' ok? detail]; REACH counts the shapes the run covered."
  [{:keys [sao-path req-path reach] :as ctx} m [kind & args]]
  (let [send! (fn [m chunks]
                (if-not (:ch m)
                  m
                  (reduce (fn [m bs]
                            (write-quietly (:ch m) bs)
                            (let [[line over] (line-after (:line m) bs)]
                              (cond-> (assoc m :line line)
                                over (assoc :live? false :overflow? true))))
                          m chunks)))
        close! (fn [m] (some-> (:ch m) .close) (assoc m :ch nil :live? false))]
    (case kind
      :connect
      (if (:live? m)
        ;; A rival, even a well-behaved one, must find the slot taken.
        (let [ch (sao-open sao-path)
              got (sao-first-bytes ch probe-ms)]
          (.close ch)
          (swap! reach update :rival-refused (fnil inc 0))
          [m (= :eof got) [:rival-got got]])
        (let [read? (first args)
              ch (sao-open sao-path)
              got (when read? (sao-first-bytes ch probe-ms))
              shape (cond (and (:overflow? m) (:ch m)) :evicted-open-then-admitted
                          (:overflow? m) :flood-close-then-admitted
                          (and (:unread? m) (not (:ch m))) :reset-close-then-admitted
                          :else :admitted)]
          ;; An evicted holder's client end may still be open; biogate closed its side.
          (some-> (:ch m) .close)
          (swap! reach update shape (fnil inc 0))
          [{:ch ch :live? true :line 0 :unread? (not read?) :overflow? false}
           (or (not read?) (hello-text? got)) [:holder-got got]]))
      :send [(send! m (first args)) true nil]
      :flood [(send! m (flood-bytes (first args) (second args))) true nil]
      ;; Take the slot if it is free, then flood without closing: the holder biogate
      ;; must evict while the client still has the socket open.
      :hold-flood (let [[m ok detail] (if (:live? m) [m true nil] (sao-step ctx m [:connect false]))]
                    [(send! m (flood-bytes (first args) (second args))) ok detail])
      :flood-close [(close! (send! m (flood-bytes (first args) (second args)))) true nil]
      :close [(close! m) true nil]
      ;; Mock sensor answers early, so the request fails, but the holder still gets
      ;; SHOW and RESULT lines it never reads: closing then resets the socket.
      :show (do (req-token req-path "root_reboot" "reboot")
                [(cond-> m (:live? m) (assoc :unread? true)) true nil]))))

(defn sao-trial
  "Run OPS from a free slot, then close the holder and require a fresh peer to get
  HELLO: whatever the ops did, a gone holder frees the slot."
  [ctx ops]
  (loop [m {:live? false :line 0} [op & more] ops trace []]
    (if op
      (let [[m' ok detail] (sao-step ctx m op)
            trace (conj trace [op detail])]
        (if ok (recur m' more trace) (do (some-> (:ch m') .close) {:ok false :trace trace})))
      ;; A live holder closes first; an evicted one stays open, as in :connect, so a
      ;; trial ending in a flood also covers eviction of a holder that never closed.
      (let [m (if (:live? m) (do (.close (:ch m)) (assoc m :ch nil :live? false)) m)
            [m' ok detail] (sao-step ctx m [:connect true])]
        (some-> (:ch m') .close)
        {:ok ok :trace (conj trace [:final detail])}))))

(defn sao-seed [] (or (some-> (System/getenv "BIOGATE_SAO_SEED") parse-long) (System/currentTimeMillis)))

(defn run-property
  "HOLDS? on REACHING, the ops that cover every shape the reach check after this
  asks for, then on TRIALS random op vectors. Left to the random ops alone, the
  reach check failed on the seeds that happened to miss a shape."
  [name trials ops-gen reaching holds?]
  (let [seed (sao-seed)
        r (tc/quick-check trials (prop/for-all [ops ops-gen] (holds? ops)) :seed seed)]
    (check (str name " on the ops that reach every shape") (holds? reaching))
    (check (str name " (" trials " trials, seed " seed ")") (:pass? r)
           (pr-str (select-keys r [:seed :shrunk :fail])))))

;; Spejare's four gates, as the shipped policy.edn states them. The clients send what it says,
;; biogate has the names, risks and prompts compiled in, and nothing else keeps the two together.
(def shipped-policy (edn/read-string (slurp (str biogate-dir "/../../configs/varv/policy.edn"))))
(def cua-rules (into {} (filter (fn [[k _]] (str/starts-with? (name k) "cua.")))
                     (get-in shipped-policy [:capability-gates :rules])))
(def cua-shown
  "The bound fields the person must be able to read in each prompt; :host is judged by its end."
  {:cua.submit [:host :action-label] :cua.credential [:host :vault-entry]
   :cua.payment [:host :amount] :cua.live_control [:ttl-s :task-id]})

;; Around biogate's 32-byte limit for one shown value, and past the 160-byte line.
(def gen-value
  (gen/let [n (gen/frequency [[3 (gen/elements [1 2 31 32 33])] [1 (gen/choose 1 180)]])
            alphabet (gen/elements ["abcdefghijklmnopqrstuvwxyz.-0123456789" "a b=;:\"\\" "aå→\t"])
            cs (gen/vector (gen/elements (vec alphabet)) n)]
    ;; A blank value is the client's to refuse, so one letter keeps every value askable.
    (str "x" (subs (apply str cs) 1))))
(def gen-cua-op
  (gen/let [rule (gen/elements (vec (sort (keys cua-rules))))
            vs (gen/vector gen-value 4)
            damage (gen/frequency [[3 (gen/return nil)] [1 (gen/elements [:drop :blank :swap :extra])]])]
    [rule (zipmap (:bind (cua-rules rule)) vs) damage]))

(defn damaged [canon how]
  (let [[a b & more :as fields] (str/split canon #";")]
    (str/join ";" (case how
                    :drop (rest fields)
                    :blank (cons (str (first (str/split a #"=")) "=") (rest fields))
                    :swap (list* b a more)
                    :extra (concat fields ["host=elsewhere"])))))

(defn readable?
  "Whether SUMMARY shows VALUE whole, or a cut marked with ... that keeps 29 bytes of the end
  END? asks for. Bytes that are not printable ASCII show as ?."
  [summary value end?]
  (let [v (apply str (map #(if (<= 0x20 (bit-and % 0xff) 0x7e) (char %) \?)
                          (.getBytes (str/replace value ";" "_") "UTF-8")))]
    (str/includes? summary (cond (<= (count v) 32) v
                                 end? (str "..." (subs v (- (count v) 29)))
                                 :else (str (subs v 0 29) "...")))))

(defn sha256-hex [& parts]
  (let [md (java.security.MessageDigest/getInstance "SHA-256")]
    (doseq [^bytes b parts] (.update md b))
    (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest md)))))

(defn next-show
  "The next whole SHOW line on SAO, which may arrive in pieces; REST holds what follows it."
  [sao rest]
  (loop [text @rest]
    (let [[line more] (str/split text #"\n" 2)]
      (cond
        (nil? more) (let [buf (java.nio.ByteBuffer/allocate 1024)
                          n (.read sao buf)]
                      (if (pos? n) (recur (str text (String. (.array buf) 0 n "ISO-8859-1"))) "overlay socket closed"))
        (str/starts-with? line "SHOW ") (do (reset! rest more) line)
        :else (recur more)))))

(defn cua-ask
  "One request at DIR's biogate: what the overlay on SAO was told and what came back."
  [dir sao rest [rule payload damage]]
  (let [policy (assoc-in shipped-policy [:capability-gates :biogate-socket] (str dir "/req.sock"))
        action (name (:action (cua-rules rule)))
        canon (cond-> (client/canonical-args (cua-rules rule) payload) damage (damaged damage))
        token (if damage
                (req-token (str dir "/req.sock") action canon)
                (:token (client/request-capability! policy rule payload)))
        ;; An unknown action is denied before any prompt, so waiting for one would only stall shrinking.
        show (if token (deref (future (next-show sao rest)) te/patience-ms "no SHOW line") "")
        [_ _ shown-action risk _ _ summary] (str/split show #" " 7)]
    {:action action :canon canon :token token :shown-action shown-action :risk risk :summary (str summary)}))

(defn cua-holds? [[rule payload damage] {:keys [action canon token shown-action risk summary]}]
  (and (= action shown-action)
       (= (name (:risk (cua-rules rule))) risk)
       (<= (count summary) 160)
       (if damage
         (str/ends-with? summary "(malformed args)")
         (every? (fn [k] (readable? summary (payload k) (= :host k))) (cua-shown rule)))
       ;; Bytes 6..8 of the token are the action id and 80..112 the hash over it and the args.
       (some? token)
       (= (subs token 160 224)
          (sha256-hex (byte-array (map #(unchecked-byte (Integer/parseInt % 16)) [(subs token 12 14) (subs token 14 16)]))
                      (byte-array 1) (.getBytes ^String canon "UTF-8")))))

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
                (when (pos? delay-ms) (Thread/sleep delay-ms)) ; test-hygiene: ok, simulate hardware sensor latency for 500ms settle guard
                (.write ch (java.nio.ByteBuffer/wrap (.getBytes (str reply "\n")))))
              (finally (.close ch))))
          (recur))
        (catch Exception _ nil)))
    {:server srv :received received}))

(defn ssh-str [^bytes bs]
  (let [buf (java.nio.ByteBuffer/allocate (+ 4 (alength bs)))]
    (.putInt buf (alength bs))
    (.put buf bs)
    (.array buf)))

(defn concat-bytes [& colls]
  (let [out (java.io.ByteArrayOutputStream.)]
    (doseq [^bytes b colls] (.write out b))
    (.toByteArray out)))

(defn agent-rpc [sock-path ^bytes payload]
  (let [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of sock-path))]
    (try
      (let [frame (java.nio.ByteBuffer/allocate (+ 4 (alength payload)))]
        (.putInt frame (alength payload))
        (.put frame payload)
        (.flip frame)
        (.write ch frame))
      (let [hdr (java.nio.ByteBuffer/allocate 4)]
        (while (.hasRemaining hdr) (.read ch hdr))
        (.flip hdr)
        (let [len (.getInt hdr)
              body (java.nio.ByteBuffer/allocate len)]
          (while (.hasRemaining body) (.read ch body))
          (.array body)))
      (finally (.close ch)))))

(defn agent-client!
  "Run ARGV as a program of the scratch HOME whose SSH_AUTH_SOCK is SOCK; a hang counts as exit :timeout."
  [home sock dir & argv]
  (let [env (assoc (select-keys (into {} (System/getenv)) ["PATH" "USER" "LANG"])
                   "HOME" home "SSH_AUTH_SOCK" sock
                   "JJ_CONFIG" (str biogate-dir "/../../configs/jj/config.toml"))
        proc (apply p/process {:dir dir :env env :out :string :err :string} argv)]
    (or (deref proc te/patience-ms nil)
        (do (te/stop! proc) {:exit :timeout :out "" :err "timed out"}))))

(let [tmp (str (fs/create-temp-dir {:prefix "biogate-e2e-"}))
      run-dir (str tmp "/run")
      mock-fast (str tmp "/mock-fast.sock")
      mock-ok (str tmp "/mock-ok.sock")
      s1 (start-mock-sensor! mock-fast 50 "MATCH")
      s2 (start-mock-sensor! mock-ok 550 "MATCH")]
  (try
    ;; 0. status reports the open(2) outcome of the SEP node: ENOENT is absent, EACCES is a present root-only node.
    (let [missing (str tmp "/sep-missing")
          locked (str tmp "/sep-locked")
          status (fn [dev] (let [r (p/sh bin "status" "--sep-device" dev "--sep-rearm" (str tmp "/rearm-missing")
                                         "--run-dir" run-dir "--passkey-path" (str tmp "/passkey-missing"))]
                             [(:exit r) (second (re-find #"(?m)^sep_device=(.*)$" (:out r)))]))]
      (spit locked "")
      (fs/set-posix-file-permissions locked "---------")
      (check "status reports sep_device=absent for a missing node"
             (= [0 "absent"] (status missing)) (pr-str (status missing)))
      ;; root bypasses mode bits, so the EACCES path only exists for the unprivileged callers this guards.
      (when-not (= uid "0")
        (check "status reports sep_device=present_unprivileged for a root-only node (EACCES)"
               (= [0 "present_unprivileged"] (status locked)) (pr-str (status locked)))))
    ;; 1. Tap-ambush test: MATCH arriving 50ms after prompt MUST be rejected by 500ms settle guard.
    (let [d1 (p/process {:err :string :out :string}
                        bin "daemon" "--run-dir" run-dir "--uid" uid
                        "--mock-sensor" mock-fast "--boot-pw-cleared"
                        "--webauthn-port" (str web-port))]
      (try
        (check "daemon publishes pubkey and sockets"
               (te/eventually #(and (fs/exists? (str run-dir "/pubkey"))
                                 (fs/exists? (str run-dir "/req.sock"))
                                 (fs/exists? (str run-dir "/sao.sock")))))
        (let [pk-text (str/trim (slurp (str run-dir "/pubkey")))]
          (check "pubkey is 64-hex + boot-gen"
                 (boolean (re-matches #"[0-9a-f]{64} [0-9a-f]{16}" pk-text))
                 pk-text))
        (let [sao-ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of (str run-dir "/sao.sock")))
              sao-buf (java.nio.ByteBuffer/allocate 1024)
              n (.read sao-ch sao-buf)
              hello (String. (.array sao-buf) 0 (max n 0))]
          (try
            (check "SAO receives HELLO with per-boot trust phrase"
                   (str/starts-with? hello "HELLO ")
                   hello)
            (check "a second SAO peer is refused while the first holds the slot"
                   (= :eof (sao-hello (str run-dir "/sao.sock"))))
            (check "the holder still gets the next SHOW after a rival was refused"
                   (let [req (future (req-token (str run-dir "/req.sock") "root_reboot" "reboot"))
                         buf (java.nio.ByteBuffer/allocate 1024)
                         n (.read sao-ch buf)]
                     @req
                     (str/starts-with? (String. (.array buf) 0 (max n 0)) "SHOW ")))
            (check "tap-ambush (50ms MATCH) is rejected by 500ms settle guard"
                   (nil? (req-token (str run-dir "/req.sock") "root_reboot" "reboot")))
            (let [h (p/sh "curl" "-fsS" (str web "/approve/test123"))]
              (check "root-owned WebAuthn approval HTML served on loopback"
                     (and (zero? (:exit h)) (str/includes? (:out h) "navigator.credentials.get"))
                     (:err h)))
            (let [health (p/sh "curl" "-fsS" (str web "/health"))]
              (check "WebAuthn /health reports ok and passkey_enrolled=false"
                     (and (zero? (:exit health)) (str/includes? (:out health) "\"passkey_enrolled\":false"))
                     (:out health)))
            (let [bad-e (p/sh "curl" "-s" "-o" "/dev/null" "-w" "%{http_code}" (str web "/enroll/00000000000000000000000000000000"))]
              (check "WebAuthn /enroll rejects invalid token (403)"
                     (= "403" (str/trim (:out bad-e)))
                     (:out bad-e)))
            (let [ep (p/sh bin "enroll-passkey" "--run-dir" run-dir "--origin" "https://asahi-guix.tailbf68ad.ts.net:8446")
                  tok (second (re-find #"/enroll/([0-9a-f]{32})" (:out ep)))
                  ep-page (when tok (p/sh "curl" "-fsS" (str web "/enroll/" tok)))
                  ep-info (when tok (p/sh "curl" "-fsS" (str web "/api/enroll-info/" tok)))
                  ;; Valid P-256 generator point G uncompressed SEC1 (0x04 || Gx || Gy) in base64url
                  ;; (32-byte Gx=6b17d1f2... Gy=4fe342e2...)
                  pk-b64u "BGtX0fLhb65G8aH4V-L5_wP3uP5r8X6p5qG-9C-Q0P1P40Li_q-0F_m6F-W5E3T2V-w2N_n2T_T8C-X9A-B8C0E"
                  _ nil]
              (check "biogate enroll-passkey generates 32-hex single-use token"
                     (some? tok)
                     (:out ep))
              (check "WebAuthn /enroll/<tok> serves passkey creation page"
                     (and ep-page (zero? (:exit ep-page)) (str/includes? (:out ep-page) "navigator.credentials.create"))
                     (when ep-page (:err ep-page)))
              (check "WebAuthn /api/enroll-info/<tok> returns rp_id and challenge"
                     (and ep-info (zero? (:exit ep-info)) (str/includes? (:out ep-info) "\"rp_id\":\"asahi-guix.tailbf68ad.ts.net\""))
                     (when ep-info (:out ep-info))))
            (finally (.close sao-ch))))
        ;; sao-ch closes with RESULT lines unread, so biogate sees ECONNRESET, not EOF.
        (check "the slot frees when its holder disconnects"
               (str/starts-with? (str (sao-hello (str run-dir "/sao.sock"))) "HELLO "))
        (finally
          (te/stop! d1))))

    ;; 1b. --sao-exe admits only a peer running what the pinned path points to now. The
    ;; pin is a symlink, like /run/current-system/profile/bin/segel; repointing it
    ;; (a system switch) must take effect without restarting biogate.
    (let [dir (str tmp "/run-pin")
          pin (str tmp "/pinned-exe")
          own-exe (str (fs/real-path "/proc/self/exe"))
          hello? #(let [got (sao-hello (str dir "/sao.sock"))]
                    (and (string? got) (str/starts-with? got "HELLO ")))
          _ (fs/create-sym-link pin (str (fs/real-path bin)))
          d (p/process {:err :string :out :string}
                       bin "daemon" "--run-dir" dir "--uid" uid
                       "--mock-sensor" mock-fast "--boot-pw-cleared"
                       "--sao-exe" (str tmp "/missing-exe") "--sao-exe" pin)]
      (try
        (te/eventually #(fs/exists? (str dir "/sao.sock")))
        ;; Repoints in any order: admission follows wherever the pin points now, and a
        ;; dangling pin admits nobody. Each admitted probe closes, so the slot is free again.
        (let [targets {:own own-exe :other (str (fs/real-path bin)) :gone (str tmp "/no-such-exe")}
              seen (atom #{})]
          (run-property "--sao-exe admission follows every repoint of the pin" 15
                        (gen/vector (gen/one-of [(gen/fmap (fn [t] [:pin t]) (gen/elements (keys targets)))
                                                 (gen/return [:probe])])
                                    1 10)
                        (mapcat (fn [t] [[:pin t] [:probe]]) (keys targets))
                        (fn [ops]
                          (fs/delete-if-exists pin)
                          (fs/create-sym-link pin (:other targets))
                          (loop [at :other [[kind t] & more] ops]
                            (case kind
                              nil true
                              :pin (do (fs/delete-if-exists pin)
                                       (fs/create-sym-link pin (targets t))
                                       (recur t more))
                              :probe (do (swap! seen conj at)
                                         (and (= (= at :own) (hello?)) (recur at more)))))))
          (check "the repoint property probed an admitted, a refused and a dangling pin"
                 (= #{:own :other :gone} @seen) (pr-str @seen)))
        (finally (te/stop! d))))

    ;; 1c. The SAO session property: no rival takes a live holder's slot, and a holder
    ;; that closes (EOF or ECONNRESET) or floods a line past rx-cap frees it for the next
    ;; peer, under random write chunking. A 256+ byte line with no newline once
    ;; wedged the slot until biogate restarted.
    (let [dir (str tmp "/run-session")
          d (p/process {:err :string :out :string}
                       bin "daemon" "--run-dir" dir "--uid" uid
                       "--mock-sensor" mock-fast "--boot-pw-cleared")
          ctx {:sao-path (str dir "/sao.sock") :req-path (str dir "/req.sock") :reach (atom {})}]
      (try
        (te/eventually #(fs/exists? (:sao-path ctx)))
        (run-property "SAO slot agrees with the session model" 25
                      (gen/vector gen-sao-op 1 10)
                      [[:connect false] [:connect true]
                       [:hold-flood 300 [100]] [:connect true]
                       [:flood-close 300 [100]] [:connect false]
                       [:close] [:connect true]]
                      #(:ok (sao-trial ctx %)))
        (let [r @(:reach ctx)]
          (println "session property reach:" (pr-str r))
          (check "the session property reached rivals, flood-closes, resets and open evictions"
                 (every? #(pos? (get r % 0)) [:rival-refused :flood-close-then-admitted
                                              :reset-close-then-admitted :evicted-open-then-admitted])
                 (pr-str r)))
        (finally (te/stop! d))))

    ;; 1d. The four cua_ gates: whatever Spejare asks, the overlay names the action at the
    ;; policy's risk and shows what is bound, and the token is for that action and those args.
    (let [dir (str tmp "/run-cua")
          mock (str tmp "/mock-cua.sock")
          sensor (start-mock-sensor! mock 0 "MATCH 600000000")
          d (p/process {:err :string :out :string}
                       bin "daemon" "--run-dir" dir "--uid" uid "--mock-sensor" mock "--boot-pw-cleared")
          seen (atom #{})
          ids (atom {})]
      (try
        (te/eventually #(te/listening? (str dir "/req.sock")))
        (with-open [sao (sao-open (str dir "/sao.sock"))]
          ;; Reading HELLO first: until biogate has taken this peer, a prompt has nowhere to go.
          (let [hello (sao-first-bytes sao te/patience-ms)
                rest (atom "")
                filled (fn [rule v] (zipmap (:bind (cua-rules rule)) (repeat v)))]
            (check "the overlay peer is taken before the first cua_ prompt" (hello-text? hello) (pr-str hello))
            (run-property "every cua_ prompt is readable, at its policy risk, and its token bound" 40
                          (gen/vector gen-cua-op 1 6)
                          (for [rule (keys cua-rules) [v damage] [["shop.example" nil] [(apply str (range 40)) nil]
                                                                  ["x" :drop] ["x" :blank] ["x" :swap] ["x" :extra]]]
                            [rule (filled rule v) damage])
                          (fn [ops]
                            (every? (fn [[rule _ damage :as op]]
                                      (let [got (cua-ask dir sao rest op)]
                                        (swap! seen conj [rule (some? damage)])
                                        (when (:token got) (swap! ids update rule (fnil conj #{}) (subs (:token got) 12 16)))
                                        (cua-holds? op got)))
                                    ops)))
            (check "the cua_ property asked all four gates, whole and malformed"
                   (= @seen (set (for [r [:cua.submit :cua.credential :cua.payment :cua.live_control] m [true false]] [r m])))
                   (pr-str @seen))
            (check "each cua_ gate signs its own action id"
                   (and (every? #(= 1 (count %)) (vals @ids)) (= 4 (count (set (vals @ids)))))
                   (pr-str @ids))))
        (finally (te/stop! d) (.close (:server sensor)))))

    ;; 1e. With the phone as the only approver (passkey enrolled, no Touch ID sensor, as with the
    ;; lid closed), biogate refuses a laptop-only action at once and never offers it to the phone.
    (let [dir (str tmp "/run-phone")
          port (te/free-port)
          url (str "http://127.0.0.1:" port)
          store "/gnu/store/0123456789abcdfghijklmnpqrsvwxyz"
          b64 (fn [^bytes bs] (.encodeToString (.withoutPadding (java.util.Base64/getUrlEncoder)) bs))
          ;; The P-256 generator point: a valid public key, and nothing here signs with it.
          point (str "04" "6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296"
                     "4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5")
          curl (fn [& args] (:out (apply p/sh "curl" "-s" args)))
          d (p/process {:err :string :out :string}
                       bin "daemon" "--run-dir" dir "--uid" uid "--boot-pw-cleared"
                       "--sep-device" (str tmp "/sep-missing") "--passkey-path" (str tmp "/passkey")
                       "--webauthn-port" (str port))
          approver (fn [action]
                     (let [args (if (= action "root_system_switch")
                                  (str store "-activate-system.scm " store "-system")
                                  "x")
                           reply (future (req-token (str dir "/req.sock") action args))
                           offered #(second (re-find (re-pattern (str "\"id\":(\\d+),\"action\":\"" action "\""))
                                                     (curl (str url "/api/pending"))))
                           id (te/eventually #(or (offered) (when (realized? reply) :refused)))]
                       (when (string? id) (curl "-X" "POST" (str url "/api/deny/" id)))
                       (when-not (nil? (deref reply te/patience-ms :no-reply))
                         (throw (ex-info "biogate signed or hung without an approval" {:action action})))
                       (if (string? id) :phone :laptop)))
          expected (merge (zipmap ["root_reboot" "root_herd_op" "ssh_sign" "jj_commit_sign"] (repeat :phone))
                          (zipmap ["root_firewall_apply" "root_roder_grab" "root_log_read" "segel_unlock"]
                                  (repeat :laptop))
                          ;; policy.edn decides for every action it has a rule for.
                          (into {} (for [rule (vals (get-in shipped-policy [:capability-gates :rules]))]
                                     [(name (:action rule)) (if (:phone-allowed rule) :phone :laptop)])))]
      (try
        (te/eventually #(te/listening? (str dir "/req.sock")))
        (let [ep (p/sh bin "enroll-passkey" "--run-dir" dir)
              tok (second (re-find #"/enroll/([0-9a-f]{32})" (:out ep)))
              body (str "{\"credId\":\"" (b64 (.getBytes "phone")) "\",\"pubkeySec1\":\""
                        (b64 (byte-array (map #(unchecked-byte (Integer/parseInt (apply str %) 16)) (partition 2 point)))) "\"}")
              enrolled (curl "-X" "POST" "-d" body (str url "/api/enroll/" tok))]
          (check "the test phone's passkey is enrolled" (str/includes? enrolled "\"ok\":true") enrolled))
        (let [got (into {} (for [action (keys expected)] [action (approver action)]))]
          (check "the phone is offered exactly the actions it may approve" (= expected got)
                 (pr-str (into {} (remove (fn [[a who]] (= who (expected a))) got)))))
        (finally (te/stop! d))))

    ;; 1f. Who may ask for what: the person's uid for every action, bio-ssh-agent's own uid for
    ;; its two signatures only, anyone else for nothing. Every action under every role, so there is
    ;; nothing to draw at random; the prompt is what the sensor saw, not biogate's own answer.
    (let [mock (str tmp "/mock-roles.sock")
          sensor (start-mock-sensor! mock 0 "DENY")
          signatures #{"ssh_sign" "jj_commit_sign"}
          actions (into (conj signatures "root_reboot" "root_herd_op" "root_system_switch" "root_firewall_apply"
                              "root_roder_grab" "root_log_read" "segel_unlock")
                        (map (comp name :action)) (vals (get-in shipped-policy [:capability-gates :rules])))
          store "/gnu/store/0123456789abcdfghijklmnpqrsvwxyz"]
      (try
        (doseq [[role uids allowed] [["the person" ["--uid" uid "--agent-uid" other-uid] actions]
                                     ["bio-ssh-agent" ["--uid" other-uid "--agent-uid" uid] signatures]
                                     ["a stranger" ["--uid" other-uid "--agent-uid" (str (inc (parse-long other-uid)))] #{}]
                                     ["a stranger, with no agent set" ["--uid" other-uid] #{}]]
                :let [dir (str tmp "/run-role-" (hash role))
                      sock (str dir "/req.sock")
                      d (apply p/process {:err :string :out :string} bin "daemon" "--run-dir" dir
                               "--mock-sensor" mock "--boot-pw-cleared" uids)]]
          (try
            (te/eventually #(te/listening? sock))
            (let [prompted (into #{} (filter (fn [action]
                                               (let [n (count @(:received sensor))]
                                                 (req-token sock action (if (= action "root_system_switch")
                                                                          (str store "-activate-system.scm " store "-system")
                                                                          "x"))
                                                 (< n (count @(:received sensor))))))
                                 actions)]
              (check (str role " can prompt for exactly the actions it may ask for") (= allowed prompted) (pr-str prompted)))
            (check (str role (if (= role "the person") " can" " cannot") " reach the password check")
                   (= (= role "the person") ;; It is asked and has no unix_chkpwd here to answer with.
                      (str/includes? (unix-ask sock "REARM 61") "NoPasswordCheck")))
            (finally (te/stop! d))))
        (finally (.close (:server sensor)))))

    ;; 2. Full cross-daemon capability flow: biogate + cap-execd + root-helper v2 + bio-ssh-agent
    (fs/delete-tree run-dir)
    (let [cap-sock (str tmp "/cap-execd.sock")
          agent-sock (str tmp "/bio-ssh-agent.sock")
          home (str tmp "/home")
          key-file (str tmp "/agent/key")
          start-agent! (fn [biogate-run-dir & {:keys [client-uid] :or {client-uid uid}}]
                         (fs/delete-if-exists agent-sock)
                         (p/process {:err :string :out :string}
                                    ssh-agent-bin "--socket" agent-sock "--key-file" key-file "--uid" client-uid
                                    "--biogate-socket" (str biogate-run-dir "/req.sock")
                                    "--biogate-pubkey" (str biogate-run-dir "/pubkey")
                                    "--allow-mock-tokens"))
          init-key! #(p/sh ssh-agent-bin "init" "--key-file" key-file)
          _ (fs/create-dirs home)
          _ (let [{:keys [exit err]} (deref (start-agent! run-dir) te/patience-ms nil)]
              (check "bio-ssh-agent without a key exits, names the init command and makes no key"
                     (and (= 1 exit) (str/includes? err "bio-ssh-agent init") (not (fs/exists? key-file)))
                     (pr-str exit err)))
          identity-line (str/trim (:out (init-key!)))
          _ (check "init makes a private key and prints its public half"
                   (and (str/starts-with? identity-line "ssh-ed25519 ")
                        (= "rw-------" (fs/posix->str (fs/posix-file-permissions key-file)))
                        (= identity-line (str/trim (slurp (str key-file ".pub"))))))
          _ (check "a second init keeps the identity" (= identity-line (str/trim (:out (init-key!)))))
          rh-root (str tmp "/rh-root")
          ok-cmd (str rh-root "/reboot-ok")
          ran-file (str rh-root "/rebooted")
          _ (do (fs/create-dirs (str rh-root "/proc/sys/kernel/random"))
                (spit (str rh-root "/proc/sys/kernel/random/boot_id") "0b1e5f0a-1111-2222-3333-444455556666\n")
                (spit ok-cmd (str "#!/bin/sh\necho ran >> " ran-file "\n"))
                (fs/set-posix-file-permissions ok-cmd "rwx------"))
          d2 (p/process {:err :string :out :string}
                        bin "daemon" "--run-dir" run-dir "--uid" uid
                        "--mock-sensor" mock-ok "--boot-pw-cleared")
          _ (check "biogate daemon starts cleanly" (te/eventually #(fs/exists? (str run-dir "/pubkey"))))
          ce (p/process {:err :string :out :string}
                        cap-execd-bin "--socket" cap-sock "--pubkey" (str run-dir "/pubkey")
                        "--uid" uid "--allow-mock-tokens" "--dry-run")
          rh (p/process {:err :string :out :string}
                        root-helper-bin "--root" rh-root "--uid" uid "--heavy-max" "1000"
                        "--reboot-command" ok-cmd "--biogate-pubkey" (str run-dir "/pubkey")
                        "--allow-mock-tokens")
          agents (atom [(start-agent! run-dir)])]
      (try
        (check "cap-execd, root-helper v2, and bio-ssh-agent listen"
               (te/eventually #(and (fs/exists? cap-sock)
                                 (fs/exists? (str rh-root "/run/root-helper/socket"))
                                 (te/listening? agent-sock))))

        ;; 2a. cap-execd: valid token succeeds once, immediate replay refused, args tamper refused
        (let [tok (req-token (str run-dir "/req.sock") "root_herd_op" "restart tailscaled")]
          (check "biogate mints 384-hex token bound to this process"
                 (and tok (= 384 (count tok))))
          (check "cap-execd accepts valid token for allowlisted herd op"
                 (= "ok" (unix-ask cap-sock (str tok " root_herd_op restart tailscaled"))))
          (let [again (unix-ask cap-sock (str tok " root_herd_op restart tailscaled"))]
            (check "cap-execd refuses immediate replay of same nonce" (str/includes? again "nonce replayed") again)))
        (let [tok-tamper (req-token (str run-dir "/req.sock") "root_herd_op" "restart tailscaled")]
          (check "cap-execd refuses tampered args hash"
                 (str/includes? (unix-ask cap-sock (str tok-tamper " root_herd_op stop roder")) "args hash mismatch")))
        (let [act-hash "0123456789abcdfghijklmnpqrsvwxyz"
              act-prog (str "/gnu/store/" act-hash "-activate-system.scm")
              system "/gnu/store/zyxwvsrqpnmlkjihgfdcba9876543210-system"
              switch! (fn [args] (p/sh bin "exec" "--socket" (str run-dir "/req.sock") "--target" cap-sock
                                       "--action" "root_system_switch" "--args" args))
              prompts #(count @(:received s2))
              before (prompts)
              ex (switch! (str act-prog " " system))
              shown (last @(:received s2))]
          (check "biogate exec approves and runs root_system_switch for '<activate-system.scm> <system>'"
                 (and (zero? (:exit ex)) (= "ok" (str/trim (:out ex))))
                 (str (:exit ex) " " (:out ex) " " (:err ex)))
          (check "the switch prompt shows the activate program's full 32-char store hash"
                 (and (= (inc before) (prompts)) (str/ends-with? shown (str "Switch system: " act-hash)))
                 (pr-str shown))
          (doseq [[what args] [["a bare activate program (no system to bind)" act-prog]
                               ["a bare -system path" system]
                               ["system and program swapped" (str system " " act-prog)]
                               ["a program outside /gnu/store" (str "/tmp/" act-hash "-activate-system.scm " system)]]]
            (let [n (prompts)
                  bad (switch! args)]
              (check (str "biogate refuses root_system_switch for " what " without prompting")
                     (and (not (zero? (:exit bad))) (= n (prompts)))
                     (str (:exit bad) " " (:out bad) " " (:err bad))))))

        ;; 2a'. cap-execd for real (no --dry-run) on a harmless store-built activate-system.scm: the
        ;; daemon builds any such path for uid 1000, so the token must also pin the -system it lands on.
        (let [live-sock (str tmp "/cap-execd-live.sock")
              fake-prog (str/trim (:out (p/sh "guix" "build" "-e"
                                              "(program-file \"activate-system.scm\" #~(begin (display \"fake activation ran\") (newline)))")))
              landed (str (fs/real-path "/var/guix/profiles/system"))
              other (->> (fs/glob "/var/guix/profiles" "system-*-link")
                         (map #(str (fs/real-path %)))
                         (remove #{landed})
                         first)
              ce-live (p/process {:err :string :out :string}
                                 cap-execd-bin "--socket" live-sock "--pubkey" (str run-dir "/pubkey")
                                 "--uid" uid "--allow-mock-tokens")
              run! (fn [system] (p/sh bin "exec" "--socket" (str run-dir "/req.sock") "--target" live-sock
                                      "--action" "root_system_switch" "--args" (str fake-prog " " system)))]
          (try
            (check "live cap-execd listens" (te/eventually #(fs/exists? live-sock)))
            (let [ok-run (run! landed)]
              (check "live cap-execd runs the bound program and accepts the system the profile landed on"
                     (and (zero? (:exit ok-run)) (str/includes? (:out ok-run) "fake activation ran")
                          (= "ok" (last (str/split-lines (:out ok-run)))))
                     (pr-str ok-run)))
            (when other
              (let [bad-run (run! other)]
                (check "live cap-execd reports a program that did not land on the approved system"
                       (and (= 1 (:exit bad-run))
                            (str/includes? (:out bad-run) "refused: activation switched to a different system than the one approved"))
                       (pr-str bad-run))))
            (finally (te/stop! ce-live))))

        ;; 2b. root-helper v2: bare reboot & file-drop refused; valid CapTokenV1 succeeds once & replay fails
        (let [rh-sock (str rh-root "/run/root-helper/socket")]
          (check "root-helper v2 refuses bare socket reboot"
                 (str/includes? (unix-ask rh-sock "reboot") "CapTokenV1"))
          (spit (str rh-root "/run/root-helper/requests/reboot") "")
          (Thread/sleep 150) ; test-hygiene: ok, verify root-helper daemon ignores file-drop reboot
          (check "root-helper v2 refuses file-drop requests/reboot"
                 (not (fs/exists? ran-file)))
          (let [tok-rb (req-token (str run-dir "/req.sock") "root_reboot" "reboot")]
            (check "root-helper v2 accepts valid CapTokenV1(.root_reboot)"
                   (= "ok" (unix-ask rh-sock (str "cap " tok-rb " reboot"))))
            (check "root-helper v2 ran reboot command once"
                   (and (fs/exists? ran-file) (= 1 (count (str/split-lines (slurp ran-file))))))
            (let [again (unix-ask rh-sock (str "cap " tok-rb " reboot"))]
              (check "root-helper v2 refuses immediate replay" (str/includes? again "nonce replayed") again))))

        ;; 2c. bio-ssh-agent: lists identity, signs SSHSIG git blob, refuses unknown blob
        (let [ids-resp (agent-rpc agent-sock (byte-array [11]))
              _ (check "bio-ssh-agent answers REQUEST_IDENTITIES (code 12)"
                       (= 12 (bit-and (aget ids-resp 0) 0xff)))
              pk-len (.getInt (java.nio.ByteBuffer/wrap ids-resp 5 4))
              pk-blob (java.util.Arrays/copyOfRange ids-resp 9 (+ 9 pk-len))
              ;; Valid SSHSIG git blob
              sshsig (concat-bytes (.getBytes "SSHSIG" "UTF-8")
                                   (ssh-str (.getBytes "git" "UTF-8"))
                                   (ssh-str (byte-array 0))
                                   (ssh-str (.getBytes "sha512" "UTF-8"))
                                   (ssh-str (.getBytes "deadbeef" "UTF-8")))
              sign-req (concat-bytes (byte-array [13]) (ssh-str pk-blob) (ssh-str sshsig) (byte-array [0 0 0 0]))
              sign-resp (agent-rpc agent-sock sign-req)
              bad-req (concat-bytes (byte-array [13]) (ssh-str pk-blob) (ssh-str (.getBytes "hostile-blob" "UTF-8")) (byte-array [0 0 0 0]))
              bad-resp (agent-rpc agent-sock bad-req)]
          (check "bio-ssh-agent signs SSHSIG git blob after biogate approval (code 14)"
                 (= 14 (bit-and (aget sign-resp 0) 0xff)))
          (check "bio-ssh-agent fails closed on unrecognized blob (code 5)"
                 (= 5 (bit-and (aget bad-resp 0) 0xff))))

        ;; 2d. bio-ssh-agent behind the real clients, with the shipped jj config.
        (let [prompts #(count @(:received s2))
              client! (partial agent-client! home agent-sock)
              prompted (fn [f] (let [n (prompts) r (f)] [(- (prompts) n) r]))
              restart-agent! (fn [biogate-run-dir & opts]
                               (te/stop! (peek @agents))
                               (swap! agents conj (apply start-agent! biogate-run-dir opts))
                               (te/eventually #(te/listening? agent-sock)))
              identities #(str/trim (:out (client! tmp "ssh-add" "-L")))
              repo (str tmp "/repo")
              signers (str tmp "/allowed-signers")
              trust (str "signing.backends.ssh.allowed-signers=" (pr-str signers))
              jj! (fn [& args] (apply client! repo "jj" "--config" trust "--config" (str "signing.key=" (pr-str (str key-file ".pub"))) args))
              signature #(str/trim (:out (jj! "log" "--no-graph" "-r" % "-T" "if(signature, signature.status(), \"none\")")))
              keygen-sign! (fn [text]
                             (fs/delete-if-exists (str tmp "/note.sig"))
                             (spit (str tmp "/note") text)
                             (client! tmp "ssh-keygen" "-Y" "sign" "-n" "git" "-f" (str key-file ".pub") "note"))
              verified? (fn []
                          (zero? (:exit (p/sh {:in (fs/file tmp "note")} "ssh-keygen" "-Y" "verify" "-n" "git" "-I" "me"
                                              "-f" signers "-s" (str tmp "/note.sig")))))]
          (fs/create-dirs repo)
          (spit signers (str "* " identity-line "\n"))
          (check "ssh-add lists the initialized identity" (= identity-line (identities)) (identities))
          (let [[n _] (prompted #(do (client! repo "jj" "git" "init" ".") (jj! "commit" "-m" "one") (jj! "describe" "-m" "two")))]
            (check "ordinary jj commits neither prompt nor sign" (= [0 "none"] [n (signature "@-")]) (pr-str n (signature "@-"))))
          (let [[n r] (prompted #(jj! "sign" "-r" "@-"))]
            (check "jj sign prompts once and leaves a good signature" (= [1 0 "good"] [n (:exit r) (signature "@-")])
                   (pr-str n r (signature "@-"))))

          (check "bio-ssh-agent restarts" (restart-agent! run-dir))
          (check "the identity survives the restart" (= identity-line (identities)) (identities))
          (let [[n r] (prompted #(keygen-sign! "after restart"))]
            (check "a signature after the restart prompts once and verifies against the key trusted before it"
                   (and (= [1 0] [n (:exit r)]) (verified?)) (pr-str n r)))

          (with-open [_ (sao-open agent-sock)]
            (check "a client that connects and says nothing does not hold up the next one"
                   (= identity-line (identities))))

          (let [port (te/free-port)
                sshd (->> (str/split-lines (:out (p/sh "guix" "build" "openssh")))
                          (map #(str % "/sbin/sshd")) (filter fs/exists?) first)
                host-key (str tmp "/host-key")
                conf (str tmp "/sshd_config")
                _ (p/sh "ssh-keygen" "-q" "-t" "ed25519" "-N" "" "-f" host-key)
                _ (spit (str tmp "/authorized") (str identity-line "\n"))
                _ (spit conf (str "ListenAddress 127.0.0.1:" port "\nHostKey " host-key "\nAuthorizedKeysFile " tmp "/authorized\n"
                                  "PidFile none\nStrictModes no\nPasswordAuthentication no\nKbdInteractiveAuthentication no\n"))
                d (p/process {:out :string :err :string} sshd "-D" "-e" "-f" conf)]
            (try
              (check "sshd listens" (te/eventually #(try (.close (java.net.Socket. "127.0.0.1" (int port))) true
                                                         (catch java.io.IOException _ false))))
              (let [[n r] (prompted #(client! tmp "ssh" "-F" "/dev/null" "-o" "BatchMode=yes" "-o" "StrictHostKeyChecking=accept-new"
                                              "-o" (str "UserKnownHostsFile=" tmp "/known") "-o" "IdentityFile=none"
                                              "-p" (str port) (str (System/getProperty "user.name") "@127.0.0.1") "echo in"))]
                (check "ssh logs in to a current sshd after one prompt" (= [1 0 "in\n"] [n (:exit r) (:out r)]) (pr-str n r)))
              (finally (te/stop! d))))

          (let [mock-no (str tmp "/mock-no.sock")
                s3 (start-mock-sensor! mock-no 0 "DENY")
                no-dir (str tmp "/run-no")
                d3 (p/process {:err :string :out :string}
                              bin "daemon" "--run-dir" no-dir "--uid" uid "--mock-sensor" mock-no "--boot-pw-cleared")]
            (try
              (check "the declining biogate listens" (te/eventually #(te/listening? (str no-dir "/req.sock"))))
              (restart-agent! no-dir)
              (let [r (keygen-sign! "declined")]
                (check "a declined prompt signs nothing"
                       (and (= 1 (count @(:received s3))) (not (zero? (:exit r))) (not (fs/exists? (str tmp "/note.sig"))))
                       (pr-str @(:received s3) r)))
              (finally (te/stop! d3) (.close (:server s3)))))

          ;; Two uids need root, so here the test is the stranger and the agent expects another uid.
          (restart-agent! run-dir :client-uid other-uid)
          (let [[n r] (prompted #(vector (:exit (client! tmp "ssh-add" "-L")) (:exit (keygen-sign! "stranger"))))]
            (check "the agent neither lists nor signs, and prompts nobody, for a uid that is not its client's"
                   (and (zero? n) (not-any? zero? r) (not-any? #{:timeout} r) (not (fs/exists? (str tmp "/note.sig"))))
                   (pr-str n r))))

        (finally
          (run! te/stop! @agents)
          (te/stop! rh)
          (te/stop! ce)
          (te/stop! d2))))
    (finally
      (.close (:server s1))
      (.close (:server s2))
      (fs/delete-tree tmp))))

(println (if (zero? @failures) "biogate-e2e: all passed" (str "biogate-e2e: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
