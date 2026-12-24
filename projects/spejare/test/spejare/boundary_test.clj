(ns spejare.boundary-test
  "The broker against real sockets that misbehave: a biogate that lies, dies or
  is not there, and model APIs that answer anything and must never be told a
  secret. No live service is contacted."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [spejare.biogate :as biogate]
            [spejare.broker :as broker]
            [spejare.keys :as keys]
            [spejare.local :as local]
            [spejare.main :as main]
            [spejare.paths :as paths]
            [spejare.perceive :as perceive]
            [spejare.props :as props]
            [spejare.segel :as segel])
  (:import [java.net InetAddress ServerSocket StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio ByteBuffer]
           [java.nio.channels ServerSocketChannel]))

(defn- with-dir [f]
  (let [dir (str (fs/create-temp-dir {:prefix "spejare-test-"}))]
    (try (f dir) (finally (fs/delete-tree dir)))))

;; ---------------------------------------------------------------- biogate

(defn- with-biogate
  "Runs (F SOCKET REQUESTS) beside a UNIX server that reads each request and
  sends CHUNKS, then closes."
  [chunks f]
  (with-dir
    (fn [dir]
      (let [path (str dir "/req.sock")
            requests (atom [])]
        (with-open [srv (ServerSocketChannel/open StandardProtocolFamily/UNIX)]
          (.bind srv (UnixDomainSocketAddress/of path))
          (let [serving (future
                          (try
                            (while true
                              (with-open [ch (.accept srv)]
                                (let [buf (ByteBuffer/allocate 4096)
                                      n (.read ch buf)]
                                  (swap! requests conj (String. (.array buf) 0 (max n 0) "UTF-8")))
                                (doseq [c chunks] (.write ch (ByteBuffer/wrap (.getBytes ^String c "UTF-8"))))))
                            (catch java.io.IOException _ nil)))
                r (f path requests)]
            (.close srv)
            @serving
            r))))))

(def gen-hex (gen/elements "0123456789abcdef"))
(def gen-token (gen/fmap #(apply str %) (gen/vector gen-hex 384)))

(def gen-reply
  "[valid? text]: a true approval, or something near one."
  (gen/let [token gen-token
            cut (gen/elements [0 1 383])
            i (gen/choose 0 383)]
    (gen/frequency
     [[3 (gen/return [true (str "OK " token "\n")])]
      [6 (gen/fmap #(vector false %)
                   (gen/elements [(str "OK " (subs token 0 cut) "\n")
                                  (str "OK " token "0\n")
                                  (str "OK " (subs token 0 i) "g" (subs token (inc i)) "\n")
                                  (str "ok " token "\n")
                                  (str "OK " token " DENIED\n")
                                  (str "DENIED " token "\n")
                                  (str token "\n")
                                  "DENIED unknown action\n" "OK\n" "\n" ""]))]])))

(deftest only-a-whole-token-starts-control
  (props/check "biogate replies" 150 #{:approved :refused :absent}
               (prop/for-all [[valid text] gen-reply
                              cut (gen/choose 0 400)
                              there (gen/frequency [[6 (gen/return true)] [1 (gen/return false)]])]
                 (let [cut (min cut (count text))
                       token (second (re-find #"([0-9a-f]{384})" text))
                       acts (atom [])
                       session (fn [socket]
                                 (broker/control!
                                  {:observe! (constantly {:output [100 100] :cursor [0 0] :hash "1" :elements []
                                                          :seat {:active true :preempted false}})
                                   :arm! (fn [token] (swap! acts conj token) {:active true})
                                   :disarm! (fn [] (swap! acts conj :disarm))
                                   :act! (fn [_ action] (swap! acts conj action) :ok)
                                   :approve! (partial biogate/approve! socket)
                                   :now-ms (constantly 0) :pause! (constantly nil) :audit! (constantly nil)}
                                  "t1" [{:do :type :keys [[0 45]]}]))
                       [result requests] (if there
                                           (with-biogate [(subs text 0 cut) (subs text cut)]
                                             (fn [socket requests] [(session socket) @requests]))
                                           [(session "/nonexistent/req.sock") nil])
                       approved (boolean (and valid there))]
                   (props/reached! (cond (not there) :absent approved :approved :else :refused))
                   (and (= approved (= :done (:status result)))
                        (= @acts (if approved [token {:keys [[0 45]]} :disarm] []))
                        (or (not there)
                            (= requests [(str "REQ cua_live_control 10 "
                                              (apply str (map #(format "%02x" (int %)) "task-id=t1;ttl-s=120")) "\n")])))))))

(deftest the-person-sees-every-bound-argument
  (props/check "bound arguments" 200 #{:complete :missing}
               (prop/for-all [rule-key (gen/elements (keys biogate/rules))
                              drop-one gen/boolean
                              i gen/nat
                              values (gen/vector (gen/fmap #(str "v" %) gen/string) 5)]
                 (let [bind (:bind (biogate/rules rule-key))
                       payload (zipmap bind values)
                       payload (if drop-one (assoc payload (nth bind (mod i (count bind))) nil) payload)
                       args (biogate/canonical-args (biogate/rules rule-key) payload)]
                   (props/reached! (if drop-one :missing :complete))
                   (if drop-one
                     (nil? args)
                     ;; No value may forge a second field or a second request line.
                     (= (map name (sort-by name bind))
                        (map #(first (str/split % #"=")) (str/split args #";" -1))))))))

;; ---------------------------------------------------------------- model APIs

(defn- read-request
  "The body of the HTTP request on IN."
  [in]
  (let [line (fn [] (loop [sb (StringBuilder.)]
                      (let [c (.read in)]
                        (if (or (= c 10) (= c -1)) (str/trim (str sb)) (do (.append sb (char c)) (recur sb))))))
        n (loop [n 0]
            (let [l (line)]
              (cond (= "" l) n
                    (str/starts-with? (str/lower-case l) "content-length:") (recur (parse-long (str/trim (subs l 15))))
                    :else (recur n))))
        body (byte-array n)]
    (loop [off 0]
      (when (< off n)
        (let [k (.read in body off (- n off))]
          (when (pos? k) (recur (+ off k))))))
    (String. body "UTF-8")))

(defn- with-api
  "Runs (F URL BODIES) beside an HTTP server that answers REPLY to all."
  [status ^String reply f]
  (let [bodies (atom [])]
    (with-open [ss (ServerSocket. 0 50 (InetAddress/getByName "127.0.0.1"))]
      (let [serving (future
                      (try
                        (while true
                          (with-open [s (.accept ss)]
                            (swap! bodies conj (read-request (io/input-stream (.getInputStream s))))
                            (let [b (.getBytes reply "UTF-8")
                                  out (.getOutputStream s)]
                              (.write out (.getBytes (str "HTTP/1.1 " status " X\r\nContent-Type: application/json\r\nContent-Length: "
                                                          (alength b) "\r\nConnection: close\r\n\r\n") "UTF-8"))
                              (.write out b)
                              (.flush out))))
                        (catch java.io.IOException _ nil)))
            r (f (str "http://127.0.0.1:" (.getLocalPort ss) "/") bodies)]
        (.close ss)
        @serving
        r))))

(def gen-secret (gen/fmap #(str "Zq" (apply str %)) (gen/vector gen/char-alphanumeric 10 40)))

(def gen-shaped
  "Credentials the environment does not know about."
  (gen/let [body (gen/fmap #(apply str %) (gen/vector gen/char-alphanumeric 24 40))
            prefix (gen/elements ["sk-" "ghp_" "xoxb-" "Bearer "])]
    (str prefix body)))

(def gen-number (gen/one-of [(gen/elements [-1 0 1 500 999 1000 1001 1e308 "5" nil]) (gen/choose 0 1000)]))

(def gen-model-text
  (gen/frequency
   [[4 (gen/let [boxes (gen/vector (gen/let [ns (gen/one-of [(gen/vector (gen/choose 0 1000) 4) (gen/vector gen-number 4)])
                                             label (gen/one-of [gen/string (gen/return nil) (gen/return 7)])]
                                     (assoc (zipmap ["x" "y" "w" "h"] ns) "label" label))
                                   0 5)
                 fence (gen/elements [["" ""] ["```json\n" "\n```"] ["Here: " ""]])]
         (str (first fence) (json/generate-string {"boxes" boxes}) (second fence)))]
    [1 (gen/elements ["" "{" "[]" "{\"boxes\":7}" "{\"boxes\":[7,null]}" "I cannot help" "null"])]]))

(def gen-answer
  "Which API answers, and how: [tier probability choice status]."
  (gen/frequency
   ;; A confident Jev needs four draws to agree, too rare to leave to chance.
   [[1 (gen/tuple (gen/return :jev) (gen/elements [0.75 0.99]) (gen/return "w1") (gen/return 200))]
    [4 (gen/tuple (gen/elements [:jev :openrouter :anthropic :openai])
                  (gen/elements [0.74 0.75 0.99 nil "1"])
                  (gen/elements ["w1" "w1" "none" "w9" nil])
                  (gen/frequency [[5 (gen/return 200)] [1 (gen/elements [401 500])]]))]]))

(deftest models-learn-no-secret-and-draw-only-on-the-screen
  (props/check "model tiers" 150 #{:jev :vlm :fell-back :drawn}
               (prop/for-all [env-secret gen-secret
                              shaped gen-shaped
                              [tier p choice status] gen-answer
                              text gen-model-text]
                 (with-dir
                   (fn [dir]
                     (let [image (str dir "/screen.png")
                           _ (spit image "not really a png")
                           reply (json/generate-string
                                  (case tier
                                    :jev {:answers {:task {:choice choice :probabilities {(str choice) p}}}}
                                    :anthropic {:content [{:type "text" :text text}]}
                                    {:choices [{:message {:content text}}]}))
                           env {"MY_API_TOKEN" env-secret
                                (case tier :jev "TYPESAFE_API_KEY" :openrouter "OPENROUTER_API_KEY"
                                      :anthropic "ANTHROPIC_API_KEY" :openai "OPENAI_API_KEY") "key-of-the-tier"}
                           config (perceive/config env)
                           obs (segel/observation (:secrets config)
                                                  {:output [1600 1000] :focused 1 :cursor [0.0 0.0]
                                                   :windows [{:id 1 :title (str "Notes " env-secret " " shaped) :class "term"
                                                              :x 9 :y 9 :w 700 :h 500}]})
                           prompt (str "circle notes " shaped " " env-secret)]
                       (with-api status reply
                         (fn [url bodies]
                           (let [config (update config (if (= :jev tier) :jev :vlm) assoc :endpoint url)
                                 found (perceive/locate config prompt obs (when (not= :jev tier) image))
                                 drawn (atom nil)
                                 result (broker/annotate! {:observe! (constantly obs) :locate (constantly found)
                                                           :annotate! (fn [ops] (reset! drawn ops) {:ok true})
                                                           :now-ms (constantly 0) :audit! (constantly nil)}
                                                          prompt {})]
                             (props/reached! (case (:tier found) :local :fell-back (:tier found)))
                             (when (= :drawn (:status result)) (props/reached! :drawn))
                             (and (= 1 (count @bodies))
                                  (not-any? #(or (str/includes? % env-secret) (str/includes? % shaped)
                                                 (str/includes? % "key-of-the-tier"))
                                            @bodies)
                                  (or (not= :jev (:tier found)) (and (= "w1" choice) (contains? #{0.75 0.99} p) (= 200 status)))
                                  (every? (fn [{:keys [x y w h label]}]
                                            (and (<= 0 x 1599) (<= 0 y 999) (<= (+ x (or w 0)) 1600) (<= (+ y (or h 0)) 1000)
                                                 (not (re-find #"\p{Cntrl}" (str label)))))
                                          (filter #(#{:box :label :ring} (:kind %)) @drawn))))))))))))

;; ---------------------------------------------------------------- the test approval

(deftest the-test-approval-never-reaches-the-session-desktop
  (props/check "isolated?" 100 #{:isolated :live}
               (prop/for-all [at (gen/elements [:scratch :scratch :live :link-to-live :dotted-live :missing :unnamed :runtime :link-to-runtime])
                              live-by-link gen/boolean]
                 (with-dir
                   (fn [dir]
                     (doseq [f ["live" "scratch"]] (spit (str dir "/" f) ""))
                     (fs/create-sym-link (str dir "/link") (str dir "/live"))
                     (fs/create-dirs (str dir "/user"))
                     (spit (str dir "/user/segel-wayland-1.sock") "")
                     (fs/create-sym-link (str dir "/link2") (str dir "/user/segel-wayland-1.sock"))
                     (let [path {:scratch (str dir "/scratch") :live (str dir "/live") :link-to-live (str dir "/link")
                                 :dotted-live (str dir "/./live") :missing (str dir "/none")
                                 :runtime (str dir "/user/segel-wayland-1.sock") :link-to-runtime (str dir "/link2")}]
                       (props/reached! (if (= :scratch at) :isolated :live))
                       (= (= :scratch at)
                          (main/isolated? {"SEGEL_SOCKET" (str dir (if live-by-link "/link" "/live")) "XDG_RUNTIME_DIR" (str dir "/user")}
                                          {:segel-socket (path at)}))))))))

(def programs
  "Each program's variable, its place in the monorepo, and its fallback."
  [[paths/gate "SPEJARE_GATE_BIN" "bazel-bin/projects/spejare/spejare_gate" #(str % "/projects/spejare/build/spejare-gate")]
   [paths/moonshine "SPEJARE_MOONSHINE_BIN" "projects/moonshine-mini/bin/moonshine-mini" (constantly "moonshine-mini")]])

(deftest a-program-is-named-then-the-monorepos-then-the-fallback
  (props/check "program lookup" 100 #{:named :built :not-built :lone-checkout}
               (prop/for-all [[lookup variable in-monorepo fallback] (gen/elements programs)
                              named (gen/frequency [[1 (gen/elements ["/opt/x y" "/nonexistent"])] [3 (gen/elements [nil ""])]])
                              workspace gen/boolean
                              built gen/boolean]
                 (with-dir
                   (fn [dir]
                     (let [root (str (fs/real-path dir))
                           project (str root "/projects/spejare")
                           file (str root "/" in-monorepo)
                           got (do (fs/create-dirs project)
                                   (when workspace (spit (str root "/MODULE.bazel") ""))
                                   (when built (fs/create-dirs (fs/parent file)) (spit file ""))
                                   (lookup (cond-> {} named (assoc variable named)) project))
                           at (cond (seq named) :named (not workspace) :lone-checkout built :built :else :not-built)]
                       (props/reached! at)
                       (= got (case at :named named :built file (fallback root)))))))))

;; ---------------------------------------------------------------- the command line

(def gen-word (gen/such-that seq (gen/fmap #(apply str %) (gen/vector gen/char-alphanumeric 1 8))))

(def gen-option
  "[tokens parsed] of one option of annotate."
  (gen/one-of [(gen/return [["--dry-run"] {:dry-run true}])
               (gen/let [k (gen/elements [:segel-socket :image]) v gen-word]
                 [[(str "--" (name k)) v] {k v}])]))

(deftest an-option-never-swallows-another
  (props/check "command line" 200 #{:parsed :swallowed-nothing}
               (prop/for-all [parts (gen/vector (gen/one-of [gen-option (gen/fmap #(vector [%] nil) gen-word)]) 0 6)
                              forgets gen/boolean
                              forgotten (gen/elements ["--segel-socket" "--image"])
                              next-option (gen/one-of [(gen/return nil) gen-option])]
                 (let [argv (into ["annotate"] (mapcat first) parts)
                       parse #(try (main/parse-args %) (catch clojure.lang.ExceptionInfo e (:error (ex-data e))))]
                   (props/reached! (if forgets :swallowed-nothing :parsed))
                   (if forgets
                     (= :usage (parse (-> argv (conj forgotten) (into (first next-option)))))
                     (= (parse argv)
                        (into {:command "annotate"
                               :prompt (str/join " " (mapcat first (remove second parts)))}
                              (map second) parts)))))))

;; ---------------------------------------------------------------- steps

(def gen-printable (gen/fmap char (gen/choose 32 126)))

(deftest every-character-has-its-own-key
  (props/check "typed text" 300 #{:typed :refused}
               (prop/for-all [s (gen/fmap #(apply str %) (gen/vector (gen/frequency [[9 gen-printable] [1 gen/char]]) 0 12))
                              other (gen/fmap #(apply str %) (gen/vector gen-printable 0 12))]
                 (let [ks (keys/text s)
                       typeable (every? #(<= 32 (int %) 126) s)]
                   (props/reached! (if typeable :typed :refused))
                   (and (= typeable (some? ks))
                        ;; Enter is a submit, which text must never contain.
                        (not-any? keys/enter? ks)
                        (= (= s other) (= ks (keys/text other))))))))

(deftest steps-round-trip-and-enter-is-a-submit
  (props/check "step grammar" 300 #{:enter :spoken :shifted}
               (prop/for-all [steps (gen/not-empty
                                     (gen/vector
                                      (gen/one-of [(gen/fmap #(vector "type" (apply str "t" %)) (gen/vector gen/char-alphanumeric 0 20))
                                                   (gen/let [mods (gen/vector (gen/elements ["ctrl" "shift" "alt" "Control"]) 0 3)
                                                             k (gen/elements ["enter" "ret" "return" "Enter" "a" "m" "j" "tab"])]
                                                     ["press" (str/join "+" (conj mods k))])])
                                      1 6))
                              glue (gen/elements [";" " ; " " then " ", then "])
                              shout gen/boolean]
                 (let [text (str/join glue (map (fn [[verb arg]] (str (cond-> verb shout str/capitalize) " " arg)) steps))
                       got (local/steps text)]
                   (when (str/includes? glue "then") (props/reached! :spoken))
                   (and (= (count steps) (count got))
                        (every? true?
                                (map (fn [[verb arg] {:keys [do keys kind]}]
                                       (let [parts (set (str/split (str/lower-case arg) #"\+"))
                                             enter (or (some #{"enter" "ret" "return"} parts)
                                                       (and (some #{"ctrl" "control"} parts) (some #{"m" "j"} parts)))
                                             [mods] (first keys)]
                                         (if (= "type" verb)
                                           (and (= :type do) (= keys (spejare.keys/text arg)))
                                           (do (when enter (props/reached! :enter))
                                               (when (parts "shift") (props/reached! :shifted))
                                               (and (= :press do) (= 1 (count keys))
                                                    (= (boolean enter) (= :form-submit kind))
                                                    (= (boolean (parts "shift")) (bit-test mods 0))
                                                    (= (boolean (parts "alt")) (bit-test mods 2)))))))
                                     steps got)))))))
