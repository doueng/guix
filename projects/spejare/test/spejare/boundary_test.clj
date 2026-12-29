(ns spejare.boundary-test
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
            [spejare.ocr :as ocr]
            [spejare.paths :as paths]
            [spejare.perceive :as perceive]
            [spejare.props :as props]
            [spejare.segel :as segel]
            [spejare.wire :as wire])
  (:import [java.net InetAddress ServerSocket StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio ByteBuffer]
           [java.nio.channels ServerSocketChannel]))

(defn- with-dir [f]
  (let [dir (str (fs/create-temp-dir {:prefix "spejare-test-"}))]
    (try (f dir) (finally (fs/delete-tree dir)))))

(defn- with-biogate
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
                     (= (map name (sort-by name bind))
                        (map #(first (str/split % #"=")) (str/split args #";" -1))))))))

(defn- read-request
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

(defn- with-server
  [answer f]
  (with-open [ss (ServerSocket. 0 50 (InetAddress/getByName "127.0.0.1"))]
    (let [serving (future
                    (try
                      (while true
                        (with-open [s (.accept ss)]
                          (let [{:keys [status body location]} (answer (read-request (io/input-stream (.getInputStream s))))
                                b (.getBytes ^String body "UTF-8")
                                out (.getOutputStream s)]
                            (.write out (.getBytes (str "HTTP/1.1 " status " X\r\n" (when location (str "Location: " location "\r\n")) "Content-Type: application/json\r\nContent-Length: "
                                                        (alength b) "\r\nConnection: close\r\n\r\n") "UTF-8"))
                            (.write out b)
                            (.flush out))))
                      (catch java.io.IOException _ nil)))
          r (f (str "http://127.0.0.1:" (.getLocalPort ss) "/"))]
      (.close ss)
      @serving
      r)))

(defn- with-api
  [status reply f]
  (let [bodies (atom [])]
    (with-server (fn [body] (swap! bodies conj body) {:status status :body reply}) #(f % bodies))))

(def gen-secret (gen/fmap #(str "Zq" (apply str %)) (gen/vector gen/char-alphanumeric 10 40)))

(def gen-shaped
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

(def gen-d1-box-reply
  (gen/frequency
   [[4 (gen/let [l (gen/elements [0.0 0.1 0.25 0.5 0.9 -0.1 1.1])
                 t (gen/elements [0.0 0.1 0.2 0.5 0.85])
                 dw (gen/elements [0.05 0.1 0.2 -0.1])
                 dh (gen/elements [0.05 0.1 0.2])
                 conf (gen/elements [0.95 0.70 0.40])]
         {:answers {:t0 {:type "box" :box {:left l :top t :right (+ l dw) :bottom (+ t dh)} :confidence conf}}})]
    [1 (gen/elements [{:answers {:t0 {:type "refusal"}}}
                      {:answers {:t0 {:type "box" :box nil :confidence 0.1}}}
                      {:answers {}}])]]))

(def gen-answer
  (gen/frequency
   [[1 (gen/tuple (gen/return :jev) (gen/elements [0.75 0.99]) (gen/return "w1") (gen/return 200))]
    [4 (gen/tuple (gen/elements [:jev :d1 :d1])
                  (gen/elements [0.74 0.75 0.99 nil "1"])
                  (gen/elements ["w1" "w1" "none" "w9" nil])
                  (gen/frequency [[5 (gen/return 200)] [1 (gen/elements [401 500])]]))]]))

(deftest models-learn-no-secret-and-draw-only-on-the-screen
  (props/check "model tiers" 150 #{:jev :d1 :fell-back :drawn}
               (prop/for-all [env-secret gen-secret
                              shaped gen-shaped
                              [tier p choice status] gen-answer
                              d1-reply gen-d1-box-reply]
                 (with-dir
                   (fn [dir]
                     (let [image (str dir "/screen.png")
                           _ (spit image "not really a png")
                           reply (json/generate-string
                                  (case tier
                                    :jev {:answers {:task {:choice choice :probabilities {(str choice) p}}}}
                                    :d1 d1-reply))
                           env {"MY_API_TOKEN" env-secret
                                "ANTHROPIC_API_KEY" "unused-anthropic"
                                "OPENAI_API_KEY" "unused-openai"
                                "LIQUID_API_KEY" "unused-liquid"
                                (case tier :jev "TYPESAFE_API_KEY" :d1 "OPENROUTER_API_KEY") "key-of-the-tier"}
                           config (perceive/config env)
                           obs (segel/observation (:secrets config)
                                                  {:output [1600 1000] :focused 1 :cursor [0.0 0.0]
                                                   :windows [{:id 1 :title (str "Notes " env-secret " " shaped) :class "term"
                                                              :x 9 :y 9 :w 700 :h 500}]})
                           prompt (str "circle notes " shaped " " env-secret)]
                       (with-api status reply
                         (fn [url bodies]
                           (let [config (-> config
                                            (assoc :ocr nil)
                                            (update (if (= :jev tier) :jev :d1) assoc :endpoint url :escalate-model nil))
                                 found (perceive/locate config prompt obs (when (not= :jev tier) image))
                                 drawn (atom nil)
                                 result (broker/annotate! {:observe! (constantly obs) :locate (constantly found)
                                                           :annotate! (fn [ops] (reset! drawn ops) {:ok true})
                                                           :now-ms (constantly 0) :audit! (constantly nil)}
                                                          prompt {})]
                             (props/reached! (case (:tier found) :local :fell-back (:tier found)))
                             (when (= :drawn (:status result)) (props/reached! :drawn))
                             (and (= 1 (count @bodies))
                                  (nil? (:vlm config))
                                  (or (= :d1 tier) (nil? (:d1 config)))
                                  (not-any? #(or (str/includes? % env-secret) (str/includes? % shaped)
                                                 (str/includes? % "key-of-the-tier"))
                                            @bodies)
                                  (or (not= :jev (:tier found)) (and (= "w1" choice) (contains? #{0.75 0.99} p) (= 200 status)))
                                  (every? (fn [{:keys [x y w h label]}]
                                            (and (<= 0 x 1599) (<= 0 y 999) (<= (+ x (or w 0)) 1600) (<= (+ y (or h 0)) 1000)
                                                 (not (re-find #"\p{Cntrl}" (str label)))))
                                          (filter #(#{:box :label :ring} (:kind %)) @drawn))))))))))))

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

(def gen-word (gen/such-that seq (gen/fmap #(apply str %) (gen/vector gen/char-alphanumeric 1 8))))

(def gen-option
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

(def gen-printable (gen/fmap char (gen/choose 32 126)))

(deftest every-character-has-its-own-key
  (props/check "typed text" 300 #{:typed :refused}
               (prop/for-all [s (gen/fmap #(apply str %) (gen/vector (gen/frequency [[9 gen-printable] [1 gen/char]]) 0 12))
                              other (gen/fmap #(apply str %) (gen/vector gen-printable 0 12))]
                 (let [ks (keys/text s)
                       typeable (every? #(<= 32 (int %) 126) s)]
                   (props/reached! (if typeable :typed :refused))
                   (and (= typeable (some? ks))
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

(defn- picture
  [content region]
  (.getBytes (pr-str [content region]) "UTF-8"))

(defn- box-for
  [body]
  (let [[_ png] (re-find #"base64,([A-Za-z0-9+/=]+)" body)
        n (mod (hash png) 900)]
    (json/generate-string {:choices [{:message {:content (json/generate-string {:boxes [{:x n :y 1 :w 10 :h 10}]})}}]})))

(defn- d1-box-for
  [body]
  (let [[_ png] (re-find #"base64,([A-Za-z0-9+/=]+)" body)
        l (/ (double (mod (hash png) 800)) 1000.0)]
    (json/generate-string {:model "liquid/d1.3"
                           :answers {"t0" {"type" "box"
                                           "box" {"left" l "top" 0.01 "right" (+ l 0.05) "bottom" 0.05}
                                           "confidence" 0.95}}})))

(def gen-look
  (gen/frequency
   [[4 (gen/tuple (gen/return :ask) (gen/elements ["the red dot" " The  red DOT " "the blue dot"]))]
    [1 (gen/tuple (gen/return :ask-racing) (gen/elements ["the red dot" "the blue dot"]))]
    [2 (gen/tuple (gen/return :show) (gen/choose 0 2))]
    [1 (gen/tuple (gen/return :slide) (gen/elements [9 40]))]
    [1 (gen/tuple (gen/return :hashes) (gen/elements [:window :frame :none]))]
    [1 (gen/tuple (gen/return :model) (gen/elements [200 200 500]))]]))

(deftest a-remembered-picture-is-the-one-on-the-screen
  (props/check "vision cache" 80 #{:hit :miss :no-hash :raced :failed}
               (prop/for-all [looks (gen/vector gen-look 1 25)]
                 (let [status (atom 200)
                       asked (atom 0)]
                   (with-server (fn [body] (swap! asked inc) {:status @status :body (d1-box-for body)})
                     (fn [url]
                       (let [world (atom {:content 0 :x 9 :hashes :window})
                             observe (fn []
                                       (let [{:keys [content x hashes]} @world]
                                         {:output [1600 1000] :display "test" :hash (when (not= :none hashes) (str "f" content x))
                                          :elements [{:id "w1" :window 1 :focused true :x x :y 9 :w 700 :h 500 :label "Notes" :class "term"
                                                      :hash (when (= :window hashes) (str "w" content))}]}))
                             racing (atom false)
                             tiers {:secrets [] :d1 {:provider :openrouter :key "k" :model "liquid/d1.3" :endpoint url} :observe! observe
                                    :photograph (fn [_ region]
                                                  (when @racing (swap! world update :content #(mod (inc %) 3)))
                                                  (picture (:content @world) region))}
                             cache (atom [])]
                         (loop [[[op arg] & more] looks kept #{}]
                           (let [{:keys [content x hashes]} @world
                                 seen [hashes content x (str/lower-case (str/join " " (re-seq #"\w+" (str arg))))]]
                             (case op
                               nil true
                               :show (do (swap! world assoc :content arg) (recur more kept))
                               :slide (do (swap! world assoc :x arg) (recur more kept))
                               :hashes (do (swap! world assoc :hashes arg) (recur more kept))
                               :model (do (reset! status arg) (recur more kept))
                               (let [obs (observe)
                                     race (= :ask-racing op)
                                     hit (contains? kept seen)
                                     before @asked
                                     got (do (reset! racing race) (perceive/locate (assoc tiers :cache cache) arg obs nil))
                                     requests (- @asked before)
                                     works (= 200 @status)
                                     _ (reset! racing false)
                                     _ (swap! world assoc :content content)
                                     truth (when (and works (or hit (not race))) (perceive/locate tiers arg obs nil))]
                                 (props/reached! (cond hit :hit (= :none hashes) :no-hash :else :miss))
                                 (when race (props/reached! :raced))
                                 (when-not works (props/reached! :failed))
                                 (cond
                                   (not= requests (if hit 0 1)) (throw (ex-info (str requests " requests, hit " hit) {}))
                                   (and truth (not= truth got)) (throw (ex-info (pr-str :stale got truth) {}))
                                   :else (recur more (cond-> kept (and works (not race) (not= :none hashes)) (conj seen)))))))))))))))

(deftest the-cache-keeps-the-newest-and-no-more
  (props/check "cache cap" 60 #{:full :evicted :kept}
               (prop/for-all [n (gen/frequency [[1 (gen/elements [1 63 64 65])] [2 (gen/return 200)]])
                              keys-used (gen/elements [3 64 65 90 90])
                              draws (gen/vector (gen/tuple (gen/frequency [[3 (gen/return :put)] [1 (gen/return :get)]]) gen/nat) 200)]
                 (let [cache (atom [])]
                   (loop [[[op i] & more] (take n draws) t 0 last-use {} seen #{}]
                     (if-not op
                       true
                       (let [k (mod (* 37 (+ t i)) keys-used)
                             got (perceive/cached cache k)
                             live (contains? last-use k)]
                         (when (and (seen k) (not live)) (props/reached! :evicted))
                         (when live (props/reached! :kept))
                         (when (= 64 (count last-use)) (props/reached! :full))
                         (when (= :put op) (perceive/remember! cache k [k t]))
                         (if (or (not= live (some? got)) (and got (not= k (first got))) (> (count @cache) 64))
                           (throw (ex-info (pr-str op k got live) {}))
                           (let [used (cond-> last-use (or live (= :put op)) (assoc k t))
                                 oldest (when (> (count used) 64) (key (apply min-key val used)))]
                             (recur more (inc t) (dissoc used oldest) (conj seen k)))))))))))

(deftest a-model-that-picks-by-place-picks-nothing
  (props/check "shuffled choice" 80 #{:agreed :by-place :single :silent-second :unsure}
               (prop/for-all [n (gen/one-of [(gen/elements [1 2 8 9]) (gen/choose 1 14)])
                              at gen/nat
                              habit (gen/elements [:meaning :meaning :place :silent-second :unsure])]
                 (let [ids (mapv #(str "w" %) (range 1 (inc n)))
                       target (nth ids (mod at n))
                       orders (atom [])]
                   (with-server
                     (fn [body]
                       (let [order (map second (re-seq #"\"(w\d+)\":" body))
                             _ (swap! orders conj order)
                             choice (if (= :place habit) (nth order (mod at n)) target)]
                         {:status (if (and (= :silent-second habit) (= 2 (count @orders))) 500 200)
                          :body (json/generate-string {:answers {:task {:choice choice :probabilities {choice (if (= :unsure habit) 0.74 0.75)}}}})}))
                     (fn [url]
                       (let [obs {:output [1600 1000]
                                  :elements (mapv (fn [id] {:id id :label (str "L" id) :class "c" :x 1 :y 1 :w 9 :h 9}) ids)}
                             {:keys [tier rects]} (perceive/locate {:secrets [] :jev {:key "k" :endpoint url}} "box the zebra" obs nil)
                             trusted (and (not= :unsure habit) (or (= 1 n) (= :meaning habit)))]
                         (props/reached! (cond (= 1 n) :single (= :meaning habit) :agreed (= :place habit) :by-place :else habit))
                         (and (= trusted (= :jev tier))
                              (or (not trusted) (= [target] (map :id rects)))
                              (some #(= ids %) @orders)
                              (every? #(= (set ids) (set %)) @orders)
                              (= (count @orders) (if (= 1 n) 1 2))))))))))

(def gen-ocr-word (gen/elements ["save" "Save" "draft" "2026" "Årlig" "as," "quit"]))

(def gen-page
  (gen/let [[w h] (gen/tuple (gen/choose 700 1600) (gen/choose 400 1000))
            [x y] (gen/tuple (gen/choose 0 500) (gen/choose 0 500))
            scale (gen/elements [1 2 3/4])
            lines (gen/vector (gen/vector (gen/tuple gen-ocr-word (gen/choose 1 60) (gen/choose 1 30)) 1 6) 0 6)]
    {:size [w h] :region {:x x :y y :w (long (* scale w)) :h (long (* scale h))}
     :lines (vec (map-indexed (fn [row line]
                                (vec (map-indexed (fn [i [text ww wh]] {:text text :x (+ 5 (* i 100)) :y (+ 3 (* row 60)) :w ww :h wh}) line)))
                              lines))}))

(defn- tsv-of
  [{:keys [size lines]} junk]
  (let [row (fn [& cells] (str/join "\t" cells))]
    (str/join "\n"
              (concat ["level\tpage_num\tblock_num\tpar_num\tline_num\tword_num\tleft\ttop\twidth\theight\tconf\ttext"
                       (row 1 1 0 0 0 0 0 0 (first size) (second size) -1 "")]
                      (mapcat (fn [n line]
                                (concat [(row 4 1 1 1 n 0 0 0 9 9 -1 "")]
                                        (map-indexed (fn [i {:keys [text x y w h]}] (row 5 1 1 1 n (inc i) x y w h 91.5 text)) line)
                                        junk))
                              (range 1 100) lines)))))

(def gen-junk
  (gen/vector (gen/elements ["" "5\t1" "5\t1\t1\t1\t1\t9\t1\t1\t9\t9\t95\t " "5\t1\t1\t1\t1\t9\tx\t1\t9\t9\t95\tsave"
                             "5\t1\t1\t1\t1\t9\t1\t1\t0\t9\t95\tsave" "5\t1\t1\t1\t1\t9\t-4\t1\t9\t9\t95\tsave"
                             "5\t1\t1\t1\t1\t9\t1\t1\t9000\t9\t95\tsave"
                             "5\t1\t1\t1\t1\t9\t1\t1\t9\t9\t12.0\tsave"
                             "5\t1\t1\t1\t1\t9\t1\t1\t9\t9\t-1\tsave"
                             "5\t1\t1\t1\t1\t9\t1\t1\t9\t9\tnan\tsave"])
              0 3))

(def gen-asked
  (gen/let [ws (gen/not-empty (gen/vector gen-ocr-word 1 2))
            [before after] (gen/elements [["" ""] ["arrow to the " " button"] ["click on " " link please"] ["circle \"" "\""]])]
    [(str before (str/join " " ws) after) (map #(str/replace (str/lower-case %) "," "") ws)]))

(deftest ocr-finds-the-only-place-that-reads-so
  (props/check "ocr" 400 #{:unique :several :absent :two-words}
               (prop/for-all [{:keys [size region lines] :as page} gen-page
                              junk gen-junk
                              [prompt wanted] gen-asked]
                 (let [plain #(str/replace (str/lower-case %) "," "")
                       places (for [line lines, i (range (count line))
                                    :let [boxes (take (count wanted) (drop i line))]
                                    :when (= wanted (map (comp plain :text) boxes))]
                                boxes)
                       got (ocr/find-text (ocr/parse-tsv (tsv-of page junk)) prompt region)
                       near (fn [exact edge up] (<= 0 (* up (- edge exact)) 1))
                       sx (/ (:w region) (first size)) sy (/ (:h region) (second size))]
                   (props/reached! (case (count places) 0 :absent 1 :unique :several))
                   (when (and got (= 2 (count wanted))) (props/reached! :two-words))
                   (if (= 1 (count places))
                     (let [[a z] ((juxt first last) (first places))
                           bottom (apply max (map #(+ (:y %) (:h %)) (first places)))]
                       (and got
                            (near (+ (:x region) (* sx (:x a))) (:x got) -1)
                            (near (+ (:y region) (* sy (:y a))) (:y got) -1)
                            (near (+ (:x region) (* sx (+ (:x z) (:w z)))) (+ (:x got) (:w got)) 1)
                            (near (+ (:y region) (* sy bottom)) (+ (:y got) (:h got)) 1)))
                     (nil? got))))))

(deftest ocr-answers-before-the-cloud-or-steps-aside
  (props/check "ocr tier" 40 #{:read :fell-through}
               (prop/for-all [program (gen/elements [:reads :reads :fails :garbage :absent :other-text])]
                 (with-dir
                   (fn [dir]
                     (let [bin (str dir "/reader")
                           image (str dir "/screen.png")
                           page {:size [800 500] :lines [[{:text (if (= :reads program) "Save" "Load") :x 80 :y 50 :w 40 :h 10}]]}
                           cloud (atom 0)]
                       (spit image "a picture")
                       (when (not= :absent program)
                         (spit bin (str "#!/bin/sh\n[ \"$*\" = 'stdin stdout --psm 6 tsv' ] || exit 9\nread -r x\n[ \"$x\" = 'a picture' ] || exit 8\n"
                                        (case program :fails "exit 1" :garbage "echo '{'" (str "echo '" (tsv-of page []) "'")) "\n"))
                         (fs/set-posix-file-permissions bin "rwx------"))
                       (with-server
                         (fn [body] (swap! cloud inc) {:status 200 :body (d1-box-for body)})
                         (fn [url]
                           (let [config (-> (perceive/config {"SPEJARE_OCR_BIN" bin "OPENROUTER_API_KEY" "key-of-the-tier"})
                                            (assoc :cache nil) (assoc-in [:d1 :endpoint] url))
                                 {:keys [tier rects ocr-ms ocr-conf]} (perceive/locate config "arrow to the save button" {:output [1600 1000] :elements []} image)]
                             (props/reached! (if (= :reads program) :read :fell-through))
                             (if (= :reads program)
                               (and (= :ocr tier) (zero? @cloud)
                                    (integer? ocr-ms) (<= 0 ocr-ms)
                                    (= 91.5 ocr-conf)
                                    (= [{:x 160 :y 100 :w 80 :h 20 :label "Save"}] rects))
                               (and (= :d1 tier) (= 1 @cloud))))))))))))

(def gen-url
  (gen/let [scheme (gen/elements ["http" "https" "HTTP"])
            [here host] (gen/elements [[true "127.0.0.1"] [true "localhost"] [true "[::1]"] [true "LOCALHOST"]
                                       [false "evil.example"] [false "localhost.evil.example"] [false "127.0.0.1.evil.example"]
                                       [false "127.0.0.1@evil.example"] [false "localhost:80@evil.example"] [false "evil.example#localhost"]
                                       [false "evil.example/127.0.0.1"] [false "evil.example\\@localhost"] [false "0.0.0.0"]
                                       [false "192.168.1.4"] [false "[::ffff:10.0.0.1]"] [false "[::2]"] [false ""]])
            port (if (re-find #"[@#/]" host) (gen/return "") (gen/elements ["" ":8080"]))]
    [here (str scheme "://" host port "/v1/chat/completions")]))

(deftest only-this-host-is-local
  (props/check "local url" 200 #{:here :elsewhere}
               (prop/for-all [[here url] (gen/one-of [gen-url (gen/fmap #(vector false %) (gen/elements ["localhost:8080" "file:///etc/passwd" "//localhost" " "]))])]
                 (let [config (try (perceive/config {"SPEJARE_LOCAL_VLM_URL" url "OPENROUTER_API_KEY" "key-of-the-tier"})
                                   (catch clojure.lang.ExceptionInfo e (ex-data e)))]
                   (props/reached! (if here :here :elsewhere))
                   (if here (= url (get-in config [:local-vlm :endpoint])) (= {:error :usage} config))))))

(deftest the-local-model-comes-first-and-sends-nothing-on
  (props/check "local model" 60 #{:local :cloud :redirect}
               (prop/for-all [local (gen/elements [:finds :finds :nothing :error :redirect])
                              redirect (gen/elements [301 302 307 308])
                              secret gen-secret]
                 (with-dir
                   (fn [dir]
                     (let [image (str dir "/screen.png")
                           cloud (atom 0) elsewhere (atom 0) bodies (atom [])]
                       (spit image "a picture")
                       (with-server (fn [body] (swap! elsewhere inc) {:status 200 :body (box-for body)})
                         (fn [away]
                           (with-server (fn [body] (swap! cloud inc) {:status 200 :body (d1-box-for body)})
                             (fn [cloud-url]
                               (with-server (fn [body]
                                              (swap! bodies conj body)
                                              (case local
                                                :finds {:status 200 :body (box-for body)}
                                                :nothing {:status 200 :body "{\"choices\":[{\"message\":{\"content\":\"{\\\"boxes\\\":[]}\"}}]}"}
                                                :error {:status 500 :body ""}
                                                :redirect {:status redirect :body "" :location away}))
                                 (fn [url]
                                   (let [config (-> (perceive/config {"SPEJARE_LOCAL_VLM_URL" url "OPENROUTER_API_KEY" "key-of-the-tier" "MY_TOKEN" secret})
                                                    (assoc :cache nil) (assoc-in [:d1 :endpoint] cloud-url))
                                         {:keys [tier]} (perceive/locate config (str "circle the dot " secret) {:output [1600 1000] :elements []} image)]
                                     (props/reached! (if (= :finds local) :local :cloud))
                                     (when (= :redirect local) (props/reached! :redirect))
                                     (and (= 1 (count @bodies)) (zero? @elsewhere)
                                          (not (str/includes? (first @bodies) secret))
                                          (if (= :finds local)
                                            (and (= :local-vlm tier) (zero? @cloud))
                                            (and (= :d1 tier) (= 1 @cloud)))))))))))))))))

(deftest only-a-plain-no-is-reassuring
  (props/check "opinion replies" 120 #{:ordinary :risky}
               (prop/for-all [[calm text] (gen/one-of [(gen/fmap #(vector true %) (gen/elements ["no" "No." " NO\n" "no!"]))
                                                       (gen/fmap #(vector false %) (gen/elements ["yes" "Yes." "" "no, but it pays" "not sure" "yes\nno" nil 0 ["no"]]))])
                              shape (gen/elements [:chat :chat :chat :bare :not-json])
                              status (gen/elements [200 200 200 500])
                              secret gen-secret]
                 (let [body (atom nil)]
                   (with-server
                     (fn [b] (reset! body b)
                       {:status status :body (case shape
                                               :chat (json/generate-string {:choices [{:message {:content text}}]})
                                               :bare (json/generate-string text)
                                               :not-json "no")})
                     (fn [url]
                       (let [answer (perceive/second-opinion (perceive/config {"SPEJARE_LOCAL_VLM_URL" url "MY_TOKEN" secret})
                                                             {:app "term" :window (str "Notes " secret) :step "type \"ls\"" :nearby [secret "Budget"]})
                             reassured (and calm (= :chat shape) (= 200 status))]
                         (props/reached! answer)
                         (and (= answer (if reassured :ordinary :risky))
                              (every? #(str/includes? @body %) ["term" "Notes" "Budget" "ls"])
                              (not (str/includes? @body secret))))))))))

(def gen-span
  (gen/one-of [(gen/tuple (gen/choose 0 60) (gen/choose 1 40))
               (gen/tuple (gen/choose 0 40) (gen/choose 21 60))]))

(deftest this-is-the-topmost-window-under-the-cursor
  (props/check "pointing" 300 #{:one :stacked :none :named}
               (prop/for-all [spans (gen/vector (gen/tuple gen-span gen-span) 0 5)
                              cursor (gen/one-of [(gen/tuple (gen/choose 0 100) (gen/choose 0 100))
                                                  (gen/tuple (gen/choose 40 60) (gen/choose 40 60))])
                              [points prompt] (gen/elements [[true "circle this"] [true "here"] [true "box this window please"] [true "arrow under the cursor"]
                                                             [true "label what I'm pointing at"] [true "the thing I pointed at"]
                                                             [false "circle this zebra"] [false "circle the zebra"] [false "box \"this\""] [false "every window here"]])]
                 (let [windows (vec (map-indexed (fn [i [[x w] [y h]]] {:id (str "w" i) :label "L" :class "c" :x x :y y :w w :h h}) spans))
                       [cx cy] cursor
                       inside (filter (fn [{:keys [x y w h]}] (and (contains? (set (range x (+ x w))) cx) (contains? (set (range y (+ y h))) cy))) windows)
                       {:keys [tier rects]} (perceive/locate {:secrets []} prompt {:output [100 100] :cursor cursor :elements windows} nil)]
                   (props/reached! (cond (not points) :named (empty? inside) :none (next inside) :stacked :else :one))
                   (if points
                     (and (= :local tier)
                          (= rects (if (seq inside) [(assoc (last inside) :at cursor)] [{:x cx :y cy}])))
                     (not-any? :at rects))))))

(def gen-said
  (let [target (gen/elements ["budget" "\"X, actually Y\"" "what I actually said" "“um, I mean it”" "the no wait times" "Jo's notes"])
        change (gen/elements [", actually " ", no wait " ", no, wait, " ", I mean " ". Actually, " ", no wait, actually " "… I mean, um, "])]
    (gen/let [filler (gen/elements ["" "" "okay " "OK, " "um, " "uh " "hey spejare, " "Hey Spejare um " "Okay. Uh, "])
              control gen/boolean
              verbs (gen/vector (gen/elements (if control ["click " "Move " "press "] ["circle " "draw a box around " "arrow to " "label "])) 3)
              again (gen/vector gen/boolean 2)
              targets (gen/vector (gen/one-of [target (gen/return (if control "box office" "press room"))]) 3)
              changes (gen/vector change 0 2)
              payload (gen/elements ["hello" "um, hello" "a, actually b" "ok" "\"x\", I mean y" "hey spejare" "x, no wait, type y" "type , actually"])
              types (if control gen/boolean (gen/return false))]
      (let [n (count changes)
            given (cons (first verbs) (map #(when %1 %2) again (rest verbs)))
            meant (if types (str "type " payload) (str (last (remove nil? (take (inc n) given))) (nth targets n)))]
        [(cond types :typed (= 2 n) :corrected-twice (and (= 1 n) (second given)) :corrected (= 1 n) :verb-once (seq filler) :filled :else :plain)
         (str filler
              (str/join (map str given targets changes))
              (if types meant (str (nth given n) (nth targets n))))
         meant]))))

(deftest speech-loses-its-slips-and-nothing-else
  (props/check "speech" 400 #{:typed :corrected :verb-once :corrected-twice :filled :plain :several :steps}
               (prop/for-all [parts (gen/not-empty (gen/vector gen-said 1 4))
                              glue (gen/elements ["; " " ; " ";"])]
                 (doseq [[kind] parts] (props/reached! kind))
                 (when (next parts) (props/reached! :several))
                 (let [meant (str/join (str/trim glue) (map last parts))
                       heard (local/spoken (str/join glue (map second parts)))]
                   (when (local/steps meant) (props/reached! :steps))
                   (and (= meant (str/replace heard #" *; *" ";"))
                        (= (local/steps meant) (local/steps heard)))))))

(deftest speech-never-touches-typed-text
  (props/check "dictated text" 300 #{:slip-inside :typed}
               (prop/for-all [bits (gen/not-empty (gen/vector (gen/one-of [(gen/elements [", actually " ", I mean " "um " "ok" "\"" "'" "“" " "])
                                                                           (gen/fmap str (gen/such-that #(not= \; %) gen-printable))])
                                                              1 12))
                              filler (gen/elements ["" "um, " "okay "])]
                 (let [typed (str "type " (str/join bits))]
                   (when (some #{", actually " ", I mean "} bits) (props/reached! :slip-inside))
                   (when (local/steps typed) (props/reached! :typed))
                   (= typed (local/spoken (str filler typed)))))))

(deftest a-snapshot-is-private-and-used-once
  (props/check "snapshot" 100 #{:same :moved-on :no-hash :planted}
               (prop/for-all [cursor (gen/tuple (gen/choose 0 30) (gen/choose 0 30))
                              change (gen/elements [:none :none :other-window :repaint :slide :closed :no-hash])
                              planted (gen/elements [nil nil :link :garbage :wrong-shape])
                              title gen-secret]
                 (with-dir
                   (fn [dir]
                     (let [env {"XDG_RUNTIME_DIR" dir}
                           file (str dir "/spejare-voice.edn")
                           hashed #(when (not= :no-hash change) %)
                           then {:cursor cursor :hash (hashed "f1") :output [40 40] :seat {:active false}
                                 :elements [{:id "w1" :label title :hash (hashed "a") :x 0 :y 0 :w 20 :h 31}
                                            {:id "w2" :label title :hash (hashed "b") :x 20 :y 0 :w 5 :h 31}]}
                           now (-> (assoc then :cursor [39 39])
                                   (cond-> (not (#{:none :no-hash} change)) (assoc :hash "f2"))
                                   (update :elements (fn [[a b]]
                                                       (case change
                                                         :other-window [a (assoc b :hash "b2")]
                                                         :repaint [(assoc a :hash "a2") b]
                                                         :slide [(update a :x inc) b]
                                                         :closed [b]
                                                         [a b]))))
                           spot (cond (< (first cursor) 20) :w1 (< (first cursor) 25) :w2 :else :nothing)
                           same (case change
                                  :none true
                                  :other-window (= :w1 spot)
                                  (:repaint :slide :closed) (= :w2 spot)
                                  :no-hash false)]
                       (main/save-snapshot! env then)
                       (let [mode (str (fs/posix->str (fs/posix-file-permissions file)))
                             text (slurp file)
                             kept (main/take-snapshot! env)]
                         (when planted
                           (props/reached! :planted)
                           (case planted
                             :link (do (spit (str dir "/other") (pr-str then)) (fs/create-sym-link file (str dir "/other")))
                             :garbage (spit file "{:cursor [")
                             :wrong-shape (spit file "{:cursor [1 :b] :elements []}")))
                         (props/reached! (cond (= :no-hash change) :no-hash same :same :else :moved-on))
                         (and (= "rw-------" mode)
                              (not (str/includes? text title))
                              (nil? (main/take-snapshot! env))
                              (not (fs/exists? file {:nofollow-links true}))
                              (= (main/as-pointed kept now) (cond-> now same (assoc :cursor cursor)))
                              (= (main/as-pointed nil now) now)))))))))

(deftest keepalive-reuses-one-socket-and-recovers-on-eviction
  (props/check "keepalive socket" 40 #{:reused :reconnected}
               (prop/for-all [calls (gen/vector (gen/elements [:ok :evict-after]) 2 8)]
                 (with-dir
                   (fn [dir]
                     (let [path (str dir "/segel.sock")
                           accepts (atom 0)]
                       (wire/close-all!)
                       (with-open [srv (ServerSocketChannel/open StandardProtocolFamily/UNIX)]
                         (.bind srv (UnixDomainSocketAddress/of path))
                         (let [serving (future
                                         (try
                                           (while true
                                             (with-open [ch (.accept srv)]
                                               (swap! accepts inc)
                                               (let [in (java.io.BufferedReader.
                                                         (java.io.InputStreamReader.
                                                          (java.nio.channels.Channels/newInputStream ch) "UTF-8"))]
                                                 (loop []
                                                   (when-let [line (.readLine in)]
                                                     (let [reply (.getBytes (str "echo:" line "\n") "UTF-8")]
                                                       (.write ch (ByteBuffer/wrap reply)))
                                                     (when-not (str/starts-with? line "evict:")
                                                       (recur)))))))
                                           (catch Exception _ nil)))
                               reqs (mapv (fn [i kind] (str (if (= :evict-after kind) "evict:" "ok:") i))
                                          (range) calls)
                               results (try
                                         (mapv #(wire/ask-keepalive path % 2000 true) reqs)
                                         (finally
                                           (wire/close-all!)
                                           (.close srv)
                                           @serving))
                               want (mapv #(str "echo:" %) reqs)
                               evictions (count (filter #{:evict-after} (butlast calls)))]
                           (when (= 1 @accepts) (props/reached! :reused))
                           (when (> @accepts 1) (props/reached! :reconnected))
                           (and (= want results)
                                (= @accepts (inc evictions)))))))))))

(deftest damage-noise-filter-rejects-target-hits-and-overflow
  (props/check "damage noise" 300 #{:caret :off-target :hit-target :too-dirty :overflowed}
               (prop/for-all [win-w (gen/choose 200 1600)
                              win-h (gen/choose 200 1000)
                              tx (gen/choose 40 120)
                              ty (gen/choose 40 120)
                              overflowed (gen/frequency [[4 (gen/return false)] [1 (gen/return true)]])
                              kind (gen/elements [:caret-on-target :small-off-target :hit-target :big-off-target])]
                 (let [win {:x 0 :y 0 :w win-w :h win-h}
                       target {:x tx :y ty :w 20 :h 20}
                       rects (case kind
                               :caret-on-target [{:x (+ tx 5) :y (+ ty 2) :w 2 :h 16}]
                               :small-off-target [{:x (- win-w 20) :y (- win-h 20) :w 12 :h 12}]
                               :hit-target [{:x (- tx 8) :y ty :w 16 :h 16}]
                               :big-off-target [{:x (+ tx 40) :y (+ ty 40) :w (- win-w tx 40) :h (- win-h ty 40)}])
                       ok (segel/damage-noise-only? win target {:overflowed overflowed :rects rects})
                       dirty-big (and (= :big-off-target kind)
                                      (> (* 3 (long (:w (first rects))) (long (:h (first rects))))
                                         (* (long win-w) (long win-h))))]
                   (cond
                     overflowed (props/reached! :overflowed)
                     (= :caret-on-target kind) (props/reached! :caret)
                     (= :small-off-target kind) (props/reached! :off-target)
                     (= :hit-target kind) (props/reached! :hit-target)
                     dirty-big (props/reached! :too-dirty))
                   (= ok (boolean (and (not overflowed)
                                       (or (= :caret-on-target kind)
                                           (= :small-off-target kind)
                                           (and (= :big-off-target kind) (not dirty-big))))))))))

(deftest d1-box-grounding-enforces-bounds-thresholds-escalation-and-redaction
  (props/check "d1 openrouter" 80 #{:d1-small :d1-escalated :refusal :bad-box}
               (prop/for-all [scenario (gen/elements [:small-hit :small-doubt-escalate-ultra :refusal :bad-box])
                              secret gen-secret]
                 (let [bodies (atom [])
                       box-ok {"left" 0.25 "top" 0.20 "right" 0.50 "bottom" 0.40}
                       box-bad {"left" 0.80 "top" 0.20 "right" 0.40 "bottom" 1.20}]
                   (with-server
                     (fn [body]
                       (swap! bodies conj body)
                       (let [req (json/parse-string body)
                             ultra? (= "liquid/d1.3-ultra" (get req "model"))
                             ans (case scenario
                                   :small-hit {"type" "box" "box" box-ok "confidence" 0.88}
                                   :small-doubt-escalate-ultra
                                   (if ultra?
                                     {"type" "box" "box" box-ok "confidence" 0.91}
                                     {"type" "box" "box" box-ok "confidence" 0.58})
                                   :refusal {"type" "refusal"}
                                   :bad-box {"type" "box" "box" box-bad "confidence" 0.99})]
                         {:status 200 :body (json/generate-string {:model (get req "model") :answers {"t0" ans}})}))
                     (fn [url]
                       (let [env {"OPENROUTER_API_KEY" "openrouter-secret-key" "MY_TOKEN" secret}
                             config (-> (perceive/config env)
                                        (assoc :cache nil :ocr nil :photograph (fn [_ _] (.getBytes "png")))
                                        (assoc-in [:d1 :endpoint] url))
                             obs {:output [1000 800] :elements [{:id "w1" :window 1 :focused true :x 0 :y 0 :w 1000 :h 800
                                                                 :hash "h1" :label "App" :class "chrome"}]}
                             found (perceive/locate config (str "click Save " secret) obs nil)
                             reqs (mapv json/parse-string @bodies)]
                         (case scenario
                           :small-hit (props/reached! :d1-small)
                           :small-doubt-escalate-ultra (props/reached! :d1-escalated)
                           :refusal (props/reached! :refusal)
                           :bad-box (props/reached! :bad-box))
                         (and (not-any? #(or (str/includes? % secret) (str/includes? % "openrouter-secret-key")) @bodies)
                              (every? #(and (not (contains? % "images"))
                                            (vector? (get % "state"))
                                            (= "image_url" (get-in % ["state" 1 "type"])))
                                      reqs)
                              (case scenario
                                :small-hit (and (= :d1 (:tier found)) (= 1 (count reqs))
                                                (= "liquid/d1.3" (get (first reqs) "model"))
                                                (= [{:x 250 :y 160 :w 250 :h 160}] (:rects found)))
                                :small-doubt-escalate-ultra (and (= :d1 (:tier found)) (= 2 (count reqs))
                                                                 (= "liquid/d1.3-ultra" (get (second reqs) "model")))
                                (:refusal :bad-box) (= :local (:tier found)))))))))))

(deftest d1-batch-grounds-multiple-referents-in-one-request-and-warms-cache
  (props/check "d1 batch" 40 #{:batched :cache-hit :invalidated}
               (prop/for-all [n (gen/choose 2 6)]
                 (let [calls (atom 0)
                       prompts (mapv #(str "button_" %) (range n))]
                   (with-server
                     (fn [body]
                       (swap! calls inc)
                       (let [qs (get (json/parse-string body) "questions")
                             answers (into {} (map-indexed
                                               (fn [i [k _]]
                                                 [k {"type" "box"
                                                     "box" {"left" (* 0.1 i) "top" 0.1 "right" (+ (* 0.1 i) 0.08) "bottom" 0.2}
                                                     "confidence" 0.90}])
                                               qs))]
                         {:status 200 :body (json/generate-string {:model "liquid/d1.3" :answers answers})}))
                     (fn [url]
                       (let [cache (atom [])
                             obs1 {:output [1000 800] :display "d" :hash "f1"
                                   :elements [{:id "w1" :window 1 :focused true :x 0 :y 0 :w 1000 :h 800 :hash "w1h1" :label "App" :class "app"}]}
                             obs2 (assoc-in obs1 [:elements 0 :hash] "w1h2")
                             tiers (-> (perceive/config {"OPENROUTER_API_KEY" "k"})
                                       (assoc :cache cache :ocr nil :observe! (constantly obs1)
                                              :photograph (fn [_ _] (.getBytes "png")))
                                       (assoc-in [:d1 :endpoint] url))
                             warmed (perceive/warm-batch! tiers prompts obs1)
                             after-warm @calls
                             hits (mapv #(perceive/locate tiers % obs1 nil) prompts)
                             after-hits @calls
                             _ (perceive/locate (assoc tiers :observe! (constantly obs2)) (first prompts) obs2 nil)
                             after-stale @calls]
                         (when (= 1 after-warm) (props/reached! :batched))
                         (when (= after-warm after-hits) (props/reached! :cache-hit))
                         (when (= (inc after-hits) after-stale) (props/reached! :invalidated))
                         (and (= n warmed)
                              (= 1 after-warm)
                              (= 1 after-hits)
                              (= 2 after-stale)
                              (every? #(= :d1 (:tier %)) hits)))))))))

(deftest d1-verify-change-checks-two-images-in-state
  (props/check "d1 noul" 60 #{:yes :no}
               (prop/for-all [p (gen/elements [0.92 0.70 0.69 0.15])]
                 (let [img-counts (atom [])]
                   (with-server
                     (fn [body]
                       (let [req (json/parse-string body)
                             imgs (count (filter #(= "image_url" (when (map? %) (get % "type"))) (get req "state")))]
                         (swap! img-counts conj imgs))
                       {:status 200 :body (json/generate-string {:model "liquid/d1.3" :answers {"postcond" {"type" "noul" "noul" p}}})})
                     (fn [url]
                       (let [tiers (-> (perceive/config {"OPENROUTER_API_KEY" "k"})
                                       (assoc-in [:d1 :endpoint] url))
                             res (perceive/verify-change tiers (.getBytes "before") (.getBytes "after") "Did it open?")]
                         (props/reached! (if (:yes res) :yes :no))
                         (and (= [2] @img-counts)
                              (= :d1 (:tier res))
                              (= (:yes res) (>= p perceive/d1-postcond-min))))))))))

(deftest zoom-region-bounds-are-always-inside-frame
  (props/check "zoom region" 300 #{:zoomed :too-small :box-too-large}
               (prop/for-all [rw (gen/one-of [(gen/choose 300 799) (gen/choose 800 2000)])
                              rh (gen/one-of [(gen/choose 300 599) (gen/choose 600 1400)])
                              rx (gen/choose 0 400)
                              ry (gen/choose 0 400)
                              bx-off (gen/choose 0 500)
                              by-off (gen/choose 0 400)
                              bw (gen/one-of [(gen/choose 10 150) (gen/choose 400 1200)])
                              bh (gen/one-of [(gen/choose 10 120) (gen/choose 300 900)])]
                 (let [region {:x rx :y ry :w rw :h rh}
                       bw (min bw rw) bh (min bh rh)
                       bx (+ rx (min bx-off (- rw bw)))
                       by (+ ry (min by-off (- rh bh)))
                       box {:x bx :y by :w bw :h bh}
                       z (perceive/zoom-region box region)]
                   (cond
                     (or (< rw 800) (< rh 600)) (do (props/reached! :too-small) (nil? z))
                     (nil? z) (do (props/reached! :box-too-large) true)
                     :else (do (props/reached! :zoomed)
                               (and (>= (:x z) rx)
                                    (>= (:y z) ry)
                                    (<= (+ (:x z) (:w z)) (+ rx rw))
                                    (<= (+ (:y z) (:h z)) (+ ry rh))
                                    (>= (:w z) 320) (>= (:h z) 200)
                                    (<= (:w z) (* 2 (:h z)))
                                    (<= (:h z) (* 2 (:w z))))))))))

(deftest env-key-files-read-respect-override-and-redact
  (props/check "env key files" 120 #{:env-wins :disabled :from-file :from-kv-file :missing}
               (prop/for-all [[tier var-name filename] (gen/elements [[:d1 "OPENROUTER_API_KEY" "open_router"]
                                                                      [:jev "TYPESAFE_API_KEY" "jev"]])
                              file-kind (gen/elements [:plain :kv-quoted :blank :absent])
                              env-mode (gen/elements [:unset :set :empty])
                              file-key gen-secret
                              env-key gen-secret]
                 (with-dir
                   (fn [dir]
                     (when (not= :absent file-kind)
                       (fs/create-dirs (str dir "/.env"))
                       (spit (str dir "/.env/" filename)
                             (case file-kind
                               :plain (str "  " file-key "\n")
                               :kv-quoted (str var-name "=\"" file-key "\"\n")
                               :blank "   \n")))
                     (let [env (cond-> {"HOME" dir}
                                 (= :set env-mode) (assoc var-name env-key)
                                 (= :empty env-mode) (assoc var-name ""))
                           cfg (perceive/config env)
                           got (get-in cfg [tier :key])
                           want (case env-mode
                                  :set env-key
                                  :empty nil
                                  (when (#{:plain :kv-quoted} file-kind) file-key))]
                       (cond
                         (= :set env-mode) (props/reached! :env-wins)
                         (= :empty env-mode) (props/reached! :disabled)
                         (= :plain file-kind) (props/reached! :from-file)
                         (= :kv-quoted file-kind) (props/reached! :from-kv-file)
                         :else (props/reached! :missing))
                       (and (= want got)
                            (or (nil? want)
                                (some #{want} (:secrets cfg))))))))))

(deftest gate-falls-back-to-path-when-unbuilt
  (props/check "gate path lookup" 80 #{:named :bazel :local :on-path :missing}
               (prop/for-all [named? gen/boolean
                              bazel? gen/boolean
                              local? gen/boolean
                              on-path? gen/boolean]
                 (with-dir
                   (fn [dir]
                     (let [root (str (fs/real-path dir))
                           project (str root "/projects/spejare")
                           bazel-bin (str root "/bazel-bin/projects/spejare/spejare_gate")
                           local-bin (str project "/build/spejare-gate")
                           path-dir (str root "/bin")
                           path-bin (str path-dir "/spejare-gate")]
                       (fs/create-dirs project)
                       (spit (str root "/MODULE.bazel") "")
                       (when bazel? (fs/create-dirs (fs/parent bazel-bin)) (spit bazel-bin ""))
                       (when local? (fs/create-dirs (fs/parent local-bin)) (spit local-bin ""))
                       (when on-path?
                         (fs/create-dirs path-dir)
                         (spit path-bin "")
                         (fs/set-posix-file-permissions path-bin "rwxr-xr-x"))
                       (let [env (cond-> {"PATH" path-dir}
                                   named? (assoc "SPEJARE_GATE_BIN" "/opt/custom-gate"))
                             got (paths/gate env project)
                             [branch want] (cond
                                             named? [:named "/opt/custom-gate"]
                                             bazel? [:bazel bazel-bin]
                                             local? [:local local-bin]
                                             on-path? [:on-path path-bin]
                                             :else [:missing local-bin])]
                         (props/reached! branch)
                         (= want got))))))))

(deftest session-socket-discovers-runtime-segel-socket
  (props/check "session socket" 120 #{:explicit :display-file :wayland :stale-display-to-wayland :fallback}
               (prop/for-all [explicit? gen/boolean
                              display-file (gen/elements [:live :stale :absent])
                              wayland (gen/elements [:live :stale :absent])]
                 (with-dir
                   (fn [dir]
                     (let [rt (str dir "/run")
                           disp-sock (str rt "/segel-wayland-1.sock")
                           wl-sock (str rt "/segel-wayland-2.sock")
                           custom (str dir "/custom.sock")]
                       (fs/create-dirs rt)
                       (when (#{:live :stale} display-file)
                         (spit (str rt "/segel-session.display") "wayland-1\n"))
                       (when (= :live display-file) (spit disp-sock ""))
                       (when (= :live wayland) (spit wl-sock ""))
                       (let [env (cond-> {"XDG_RUNTIME_DIR" rt}
                                   explicit? (assoc "SEGEL_SOCKET" custom)
                                   (#{:live :stale} wayland) (assoc "WAYLAND_DISPLAY" "wayland-2"))
                             got (segel/session-socket env)
                             [branch want] (cond
                                             explicit? [:explicit custom]
                                             (= :live display-file) [:display-file disp-sock]
                                             (and (= :stale display-file) (= :live wayland)) [:stale-display-to-wayland wl-sock]
                                             (= :live wayland) [:wayland wl-sock]
                                             :else [:fallback "/tmp/segel.sock"])]
                         (props/reached! branch)
                         (= want got))))))))
