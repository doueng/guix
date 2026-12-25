(ns spejare.mcp-test
  "The MCP server as an agent meets it: lines of JSON in, lines of JSON out,
  over a simulated desktop whose windows move while approvals wait. The last
  test runs bin/spejare-mcp itself."
  (:require [babashka.process :as process]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [spejare.keys :as keys]
            [spejare.mcp :as mcp]
            [spejare.paths :as paths]
            [spejare.perceive :as perceive]
            [spejare.props :as props])
  (:import [java.io BufferedReader StringReader StringWriter]))

(defn- exchange
  "The parsed responses to LINES, each of which must be one JSON-RPC message."
  [ctx lines]
  (let [out (StringWriter.)]
    (binding [*err* (StringWriter.)]
      (mcp/serve ctx (BufferedReader. (StringReader. (str/join "\n" lines))) out))
    (mapv json/parse-string (remove #{""} (str/split (str out) #"\n")))))

(defn- call-line [id tool args]
  (json/generate-string {:jsonrpc "2.0" :id id :method "tools/call" :params {:name tool :arguments args}}))

(defn- call
  "The tool result of one call."
  [ctx tool args]
  (get (first (exchange ctx [(call-line 1 tool args)])) "result"))

(defn- body [result] (some-> (get-in result ["content" 0 "text"]) json/parse-string))

(def forbidden
  "The denylist as the person gave it, not as mcp.clj spells it."
  ["kaj" "foot" "ghostty" "alacritty" "kitty" "wezterm" "xterm" "tmux"
   "keepassxc" "1password" "bitwarden" "pass" "gopass" "polkit" "pinentry" "biogate" "greetd"])
(def editor-names ["code" "cursor" "emacs" "nvim" "vim" "zed" "intellij" "idea"])
(def harmless [["google-chrome" "Passport renewal"] ["org.gnome.Nautilus" "Barefoot photos"]
               ["calc" "Budget 2026"] ["" ""] ["firefox" "How to decode a cursory idea"]])

(defn- gen-case [s]
  (gen/let [ups (gen/vector gen/boolean (count s))]
    (apply str (map (fn [c up] (if up (str/upper-case (str c)) (str c))) s ups))))

(def gen-named-window
  "[expected-verdict window], named by where a real app puts its name."
  (gen/frequency
   [[4 (gen/let [name (gen/bind (gen/elements forbidden) gen-case)
                 wrap (gen/elements ["%s" "dev.engstrand.%sPane" "org.%s.%1$s" "%sclient" "%s-gtk-2"])
                 [class title] (gen/elements harmless)
                 in-title gen/boolean]
         [:refuse (if in-title
                    {:id "w1" :class class :label (str title " - " name)}
                    {:id "w1" :class (format wrap name) :label title})])]
    [3 (gen/let [name (gen/bind (gen/elements editor-names) gen-case)
                 wrap (gen/elements ["%s" "dev.%s.app" "jetbrains-%s" "%s-oss"])]
         [:confirm {:id "w2" :class (format wrap name) :label "main.clj"}])]
    [3 (gen/fmap (fn [[class title]] [:allow {:id "w3" :class class :label title}]) (gen/elements harmless))]
    [1 (gen/return [:refuse nil])]]))

(deftest the-strictest-window-decides
  (props/check "policy" 400 #{:refuse :confirm :allow :mixed}
               (prop/for-all [windows (gen/vector gen-named-window 0 4)]
                 (let [want (set (map first windows))
                       {:keys [verdict refusal]} (mcp/policy (map second windows))]
                   (props/reached! verdict)
                   (when (every? want [:refuse :confirm :allow]) (props/reached! :mixed))
                   (and (= verdict (or (when (empty? windows) :refuse) (some want [:refuse :confirm :allow])))
                        (= (some? refusal) (= :refuse verdict))
                        (or (not-any? (fn [[v w]] (and w (= :refuse v))) windows) (= :off-limits-app refusal)))))))

(def screen
  "What :kind says is for the promises only; the server never sees it. The
  terminal and the vault each cover a corner of a harmless window."
  (mapv (fn [i w] (assoc w :window i :id (str "w" i) :n 0)) (range)
        [{:kind :plain :label "Budget 2026" :class "calc" :x 0 :y 0 :w 700 :h 400}
         {:kind :plain :label "Mail" :class "google-chrome" :x 0 :y 500 :w 700 :h 400}
         {:kind :editor :label "notes.clj" :class "dev.zed.Zed" :x 800 :y 0 :w 700 :h 400}
         {:kind :off :label "~/src" :class "dev.engstrand.KajPane" :x 800 :y 500 :w 700 :h 400}
         {:kind :off :label "hunter2 entry - KeePassXC" :class "vault" :x 600 :y 300 :w 150 :h 150}]))

(def output [1600 1000])

(defn- under [world [px py]]
  (last (keep (fn [{:keys [window x y w h]}] (when (and (< (dec x) px (+ x w)) (< (dec y) py (+ y h))) window))
              (:windows world))))

(defn- hash-of
  "A window's hash leaves the focus out, which is less than segel promises."
  [world i]
  (format "%016x" (if i (+ (* 1000000 (inc i)) (get-in world [:windows i :n])) (:frame world))))

(defn- happen [world [event i]]
  (let [world (update world :frame inc)]
    (case event
      :repaint (update-in world [:windows i :n] inc)
      :focus (assoc world :focus i)
      ;; I takes the place of the window an action was aimed at.
      :swap (let [place #(select-keys (get-in world [:windows %]) [:x :y :w :h])]
              (-> world (update-in [:windows 0] merge (place i)) (update-in [:windows i] merge (place 0)))))))

(defn- sim-port [world]
  (let [call! (fn [call & [f]]
                (swap! world (fn [w]
                               (let [w (reduce happen w (get-in w [:events (:tick w)]))
                                     w (update w :tick inc)
                                     [w entry] (if f (f w) [w nil])]
                                 (update w :log conj (merge {:call call} entry))))))
        landing (fn [w action]
                  (if (:keys action) (:focus w) (under w (or (:move action) (:cursor w)))))]
    {:observe! (fn []
                 (let [w (call! :observe)]
                   {:output output :cursor (:cursor w) :hash (hash-of w nil) :seat (:seat w)
                    :elements (mapv #(-> % (dissoc :n :kind) (assoc :hash (hash-of w (:window %)) :focused (= (:focus w) (:window %))))
                                    (:windows w))}))
     :locate (fn [prompt obs] (call! :locate) (perceive/locate {:secrets []} prompt obs nil))
     :annotate! (fn [ops] (call! :annotate (fn [w] [w {:ops ops}])) {:ok true})
     :clear! (fn [] (call! :clear) {:ok true})
     :arm! (fn [_] (call! :arm (fn [w] [(assoc w :seat {:active true :preempted false}) nil])) {:active true})
     :disarm! (fn [] (call! :disarm (fn [w] [(assoc w :seat {:active false :preempted false}) nil])) {:active false})
     :act! (fn [{:keys [window hash]} action]
             (:answer (peek (:log (call! :act
                                         (fn [w]
                                           (if (not= hash (hash-of w window))
                                             [w {:answer :stale}]
                                             (let [on (landing w action)]
                                               [(cond-> (update w :frame inc)
                                                  (:move action) (assoc :cursor (:move action))
                                                  (:click action) (assoc :focus on))
                                                {:answer :ok :action action :on (get-in w [:windows on])}]))))))))
     :approve! (fn [rule payload]
                 (let [w (call! :approve (fn [w] [(update w :answers rest) {:rule rule :payload payload :ok (first (concat (:answers w) [true]))}]))]
                   {:ok (:ok (peek (:log w))) :token "t"}))
     :capture! (fn [_ region] (call! :capture (fn [w] [w {:region region}])) (.getBytes "png"))
     :now-ms (fn [] (:t (call! :clock)))
     :pause! (fn [] (call! :pause (fn [w] [(update w :t + 30) nil])))
     :audit! (fn [_ _] nil)}))

(defn- new-world [m]
  (atom (merge {:tick 0 :t 1000 :frame 1 :focus 0 :cursor [1590 990] :windows screen :log [] :events {}
                :answers [] :seat {:active false :preempted false}}
               m)))

(defn- context [world env] {:env env :port (constantly (sim-port world))})

(def gen-text (gen/fmap #(apply str %) (gen/vector (gen/fmap char (gen/choose 32 126)) 1 40)))

(def gen-control
  (gen/frequency
   [[4 (gen/fmap #(vector "click" {"target" %})
                 (gen/elements ["budget" "mail" "zed" "notes" "KajPane" "vault" "100,100" "900,100" "900,600" "650,350"
                                "650,550" "1590,990" "nothing here"]))]
    [4 (gen/fmap #(vector "type" {"text" %}) gen-text)]
    [2 (gen/fmap #(vector "press" {"chord" %}) (gen/elements ["ctrl+s" "enter" "tab"]))]]))

(def gen-any-session
  (gen/let [tool gen-control
            focus (gen/frequency [[8 (gen/elements [0 1 2 2 3 4])] [1 (gen/return nil)]])
            events (gen/one-of
                    [(gen/return {})
                     (gen/fmap #(into {} %)
                               (gen/vector (gen/tuple (gen/frequency [[3 (gen/choose 2 30)] [1 (gen/choose 2 120)]])
                                                      (gen/vector (gen/tuple (gen/elements [:repaint :focus :swap :focus :swap])
                                                                             (gen/choose 1 4))
                                                                  1))
                                           1 5))])
            answers (gen/frequency [[5 (gen/return [])] [2 (gen/vector gen/boolean 1 3)]])]
    {:tool tool :focus focus :events events :answers answers}))

(def gen-session
  (gen/frequency
   [[11 gen-any-session]
    ;; An editor takes the focus between the first check and the keys, a few
    ;; ticks chance alone seldom hits. :editor-came-up guards the numbers.
    [1 (gen/let [s gen-any-session
                 text gen-text
                 tick (gen/choose 2 12)]
         (assoc s :tool ["type" {"text" text}] :focus 0 :events {tick [[:focus 2]]} :answers []))]]))

(defn- unasked-in-editor?
  "Whether some input reached an editor without an approval of its own."
  [log]
  (loop [[e & more] log asked nil]
    (cond
      (nil? e) false
      (and (= :approve (:call e)) (= :cua.submit (:rule e)) (:ok e)) (recur more (:payload e))
      (and (= :act (:call e)) (= :ok (:answer e)) (not (:move (:action e))))
      (if (and (= :editor (:kind (:on e))) (not= "dev.zed.Zed" (:host asked))) true (recur more nil))
      :else (recur more asked))))

(deftest no-input-reaches-an-off-limits-app-and-editors-always-ask
  (props/check "mcp control" 500
               #{:plain :editor :refused-at-once :refused-midway :editor-came-up :denied :typed-into-editor :typed-long}
               (prop/for-all [{[tool args] :tool :keys [events focus answers] :as s} gen-session]
                 (let [world (new-world (dissoc s :tool))
                       {:strs [status refusal]} (body (call (context world {}) tool args))
                       log (:log @world)
                       landed (filter #(and (= :act (:call %)) (= :ok (:answer %))) log)
                       input (remove (comp :move :action) landed)
                       asked? (some #(= :approve (:call %)) log)
                       typed (mapcat (comp :keys :action) input)
                       ;; Where it would land on a desktop that holds still, by hand.
                       start (if (= "click" tool)
                               ({"budget" 0 "mail" 1 "zed" 2 "notes" 2 "KajPane" 3 "vault" 4
                                 "100,100" 0 "900,100" 2 "900,600" 3 "650,350" 4 "650,550" 1} (get args "target"))
                               focus)]
                   (doseq [e input] (props/reached! (:kind (:on e))))
                   (when (= "off-limits-app" refusal) (props/reached! (if asked? :refused-midway :refused-at-once)))
                   (when (and (= "approval-required" refusal) (every? :ok (filter #(= :approve (:call %)) log)))
                     (props/reached! :editor-came-up))
                   (when (some #(and (= :approve (:call %)) (not (:ok %))) log) (props/reached! :denied))
                   (when (and (= "done" status) (= "type" tool))
                     (when (= 2 focus) (props/reached! :typed-into-editor))
                     (when (< 16 (count typed)) (props/reached! :typed-long)))
                   (and (not-any? #(contains? #{:off nil} (:kind (:on %))) landed)
                        (not (unasked-in-editor? log))
                        ;; A session the person denied does nothing at all.
                        (or (not (false? (first answers))) (empty? landed))
                        (or (seq events) (not= :off (:kind (get screen start)))
                            (and (= "off-limits-app" refusal) (not asked?) (empty? landed)))
                        (or (seq events) (not-every? true? answers) (nil? start) (= :off (:kind (get screen start)))
                            (= "done" status))
                        (or (not= "done" status) (not= "type" tool) (= typed (keys/text (get args "text"))))
                        (= (some? refusal) (= "refused" status)))))))

(def secret "correct-horse-battery")

(deftest a-listing-never-tells-a-secret-or-a-vaults-title
  (props/check "look" 200 #{:found :none :searched-the-vault}
               (prop/for-all [find (gen/one-of [(gen/return nil)
                                                (gen/elements ["mail" "MAIL" "zed" "hunter2" "KeePassXC" "hidden" "absent" secret])
                                                (gen/fmap #(subs "hunter2 entry" 0 %) (gen/choose 1 13))])]
                 (let [world (new-world {:windows (assoc-in screen [1 :label] (str "Mail " secret " sk-" (apply str (repeat 20 "a"))))})
                       ctx (context world {"MY_TOKEN" secret})
                       result (call ctx "look" (if find {"find" find} {}))
                       ids (set (map #(get % "id") (get (body result) "windows")))
                       in-vault-title (and find (str/includes? "hunter2 entry - keepassxc" (str/lower-case find)))
                       ;; What may match a masked vault: its class and the word that stands for its title.
                       open (some #(str/includes? % (str/lower-case (or find ""))) ["vault" "[hidden]"])]
                   (props/reached! (if (seq ids) :found :none))
                   (when in-vault-title (props/reached! :searched-the-vault))
                   (and (false? (get result "isError"))
                        (= (boolean open) (contains? ids "w4"))
                        (or find (= #{"w0" "w1" "w2" "w3" "w4"} ids))
                        (or (not (#{"mail" "MAIL"} find)) (= #{"w1"} ids))
                        (not-any? #(str/includes? (json/generate-string result) %) [secret "hunter2" "KeePassXC" "sk-aaaa"]))))))

(deftest a-picture-needs-the-persons-switch-and-shows-no-vault
  (props/check "screenshot" 300 #{:pictured :switched-off :vault-in-view :vault-came-up :unfocused :clipped}
               (prop/for-all [switch (gen/frequency [[5 (gen/return "1")] [2 (gen/elements [nil "" "0" "true" " 1" "11"])]])
                              focus (gen/elements [0 1 2 3 nil])
                              [vx vy] (gen/tuple (gen/elements [-150 -149 650 699 700 799 800 1499 1500])
                                                 (gen/elements [-150 -149 350 399 400 499 500 899 900]))
                              [dx dy] (gen/tuple (gen/elements [0 -100 200]) (gen/elements [0 -50 300]))
                              events (gen/elements [{} {} {1 [[:focus 4]]} {2 [[:focus 4]]}])]
                 (let [world (new-world {:focus focus :events events
                                         :windows (-> screen
                                                      (update-in [4] merge {:x vx :y vy})
                                                      (update-in [0] merge {:x dx :y dy}))})
                       result (call (context world (if switch {"SPEJARE_MCP_ALLOW_SCREENSHOT" switch} {})) "screenshot" {})
                       image? (= "image" (get-in result ["content" 0 "type"]))
                       {:keys [x y w h]} (some #(:region %) (:log @world))
                       vault? (and x (some (fn [px] (and (<= x px (+ x w -1)) (<= vx px (+ vx 149)))) (range (max x vx) (+ x w)))
                                   (some (fn [py] (and (<= y py (+ y h -1)) (<= vy py (+ vy 149)))) (range (max y vy) (+ y h))))]
                   (cond
                     image? (do (props/reached! :pictured)
                                (when (and (= 0 focus) (or (neg? dx) (neg? dy))) (props/reached! :clipped)))
                     (not= "1" switch) (props/reached! :switched-off)
                     (nil? focus) (props/reached! :unfocused)
                     x (props/reached! :vault-came-up)
                     :else (props/reached! :vault-in-view))
                   (and (not vault?)
                        (or (= "1" switch) (empty? (:log @world)))
                        (or (nil? x) (and (<= 0 x (+ x w) 1600) (<= 0 y (+ y h) 1000)))
                        (or (not image?) (and (= "1" switch) focus (empty? events) (= "image/png" (get-in result ["content" 0 "mimeType"]))))
                        ;; Far from every window, the vault stops no picture.
                        (or image? (not= "1" switch) (nil? focus) (seq events) (not= [-150 -150] [vx vy]))
                        (= image? (not (get result "isError"))))))))

(def gen-id (gen/one-of [gen/small-integer (gen/elements ["" "a" "ü" 9007199254740993])]))

(def gen-line
  "[line expected], where expected is nil for silence, or [id code], the code
  nil for a result."
  (gen/let [id gen-id
            bad-id (gen/elements [nil 1.5 true [] {}])
            method (gen/elements ["ping" "initialize" "tools/list"])
            unknown (gen/elements ["" "tools/cal" "resources/list" "notifications/initialized"])
            params (gen/elements [nil {} [] 3 {:protocolVersion "1999-01-01"} {:name "rm"} {:name "clear" :arguments []}])
            junk (gen/elements ["{" "nope" "{\"jsonrpc\":" "]"])]
    (let [line #(json/generate-string (merge {:jsonrpc "2.0"} %))]
      (gen/elements
       [[(line {:id id :method method :params params}) [id nil]]
        [(line {:id id :method unknown}) [id -32601]]
        [(line {:id id :method "tools/call" :params params}) [id -32602]]
        [(line {:method "notifications/initialized"}) nil]
        [(line {:method unknown :params params}) nil]
        [(line {:method "tools/call" :params {:name "clear"}}) nil]
        [(line {:id id :result {}}) nil]
        [(line {:id bad-id :method method}) [nil -32600]]
        [(line {:id id :method 7}) [id -32600]]
        [(line {:id id}) [id -32600]]
        [(line {:jsonrpc "1.0" :id id :method method}) [id -32600]]
        [(json/generate-string [{:jsonrpc "2.0" :id id :method method}]) [nil -32600]]
        ["3" [nil -32600]]
        ["null" [nil -32600]]
        ["  " nil]
        [junk [nil -32700]]]))))

(deftest every-request-gets-its-one-answer-in-order
  (props/check "json-rpc" 300 #{:result :error-32601 :error-32602 :error-32600 :error-32700 :silence}
               (prop/for-all [lines (gen/vector gen-line 0 12)]
                 (let [world (new-world {})
                       want (keep second lines)
                       got (exchange (context world {}) (map first lines))]
                   (doseq [[_ e] lines] (props/reached! (cond (nil? e) :silence (second e) (keyword (str "error" (second e))) :else :result)))
                   (and (= want (map (juxt #(get % "id") #(get-in % ["error" "code"])) got))
                        (every? #(and (= "2.0" (get % "jsonrpc")) (not= (contains? % "result") (contains? % "error"))) got)
                        ;; A tool call without an id could never report back, so it must not act.
                        (empty? (:log @world)))))))

(def gen-bad-call
  "A call whose arguments break the tool's schema or say more than one step."
  (gen/let [[tool arg longest good] (gen/elements [["click" "target" 200 "mail"] ["type" "text" 2000 "hi"] ["press" "chord" 40 "tab"]
                                                   ["annotate" "prompt" 500 "box mail"]])
            wrong (gen/elements [nil 3 [] {} true ""])
            extra (gen/elements ["dry-run" "" "Target"])
            args (gen/elements [{} [] "x" {arg wrong} {arg (apply str (repeat (inc longest) "a"))} {arg good extra "x"}])
            several (gen/elements [["click" {"target" "mail; press enter"}] ["click" {"target" "mail then type rm"}]
                                   ["press" {"chord" "tab; click mail"}] ["press" {"chord" "hyper+q"}] ["click" {"target" " "}]
                                   ["type" {"text" "ls\n"}] ["type" {"text" "å"}]
                                   ["look" {"find" 1}] ["clear" {"all" "x"}] ["screenshot" {"region" "x"}] ["rm" {}] [nil {}]])]
    (gen/frequency [[2 (gen/return [tool args])] [1 (gen/return several)]])))

(deftest a-malformed-call-touches-nothing
  (props/check "tool arguments" 200 #{:refused}
               (prop/for-all [[tool args] gen-bad-call]
                 (let [world (new-world {})
                       [response] (exchange (context world {}) [(call-line 1 tool args)])]
                   (props/reached! :refused)
                   (and (= -32602 (get-in response ["error" "code"])) (empty? (:log @world)))))))

(deftest marks-are-drawn-and-cleared-without-an-approval
  (props/check "annotate" 60 #{:drawn :nothing-found :cleared}
               (prop/for-all [[tool args want] (gen/elements [["annotate" {"prompt" "circle the budget window"} "drawn"]
                                                              ["annotate" {"prompt" "box every window"} "drawn"]
                                                              ["annotate" {"prompt" "label hunter2"} "nothing-found"]
                                                              ["clear" {} "cleared"]])]
                 (let [world (new-world {})
                       result (call (context world {}) tool args)]
                   (props/reached! (keyword want))
                   (and (= want (get (body result) "status"))
                        (not (str/includes? (json/generate-string result) "hunter2 entry"))
                        (not-any? #{:approve :arm :act} (map :call (:log @world))))))))

(deftest a-private-window-leaves-no-pixel-reading-tier
  (let [tiers {:ocr :o :local-vlm :l :vlm :v :secrets ["s"]}]
    (is (= {:secrets ["s"]} (#'mcp/locate-tiers tiers true)))
    (is (= tiers (#'mcp/locate-tiers tiers false)))))

(deftest the-second-opinion-is-wired-only-with-a-local-vision-model
  (let [port (fn [env] (#'mcp/live-port (merge {"SEGEL_SOCKET" "/nonexistent/segel.sock"} env) "t"))]
    (is (fn? (:second-opinion (port {"SPEJARE_LOCAL_VLM_URL" "http://127.0.0.1:1/v1"}))))
    (is (nil? (:second-opinion (port {}))))))

(deftest the-program-speaks-only-the-protocol-on-stdout
  (let [{:keys [exit out]} (process/sh {:in (str (str/join "\n" [(json/generate-string {:jsonrpc "2.0" :id 1 :method "initialize"
                                                                                    :params {:protocolVersion "2025-06-18"}})
                                                                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"
                                                                "{\"jsonrpc\":\"2.0\",\"id\":\"å\",\"method\":\"tools/list\"}"
                                                                (call-line 3 "look" {})
                                                                (call-line 4 "screenshot" {})])
                                                 "\n")
                                        :extra-env {"SEGEL_SOCKET" "/nonexistent/segel.sock" "SPEJARE_MCP_ALLOW_SCREENSHOT" ""
                                                    "VIRKE_FACTS_DISABLE" "1"}}
                                       "snabb" (str paths/project "/bin/spejare-mcp"))
        [hello listed looked pictured :as all] (map json/parse-string (str/split-lines out))]
    (is (= 0 exit))
    (is (= [1 "å" 3 4] (map #(get % "id") all)))
    (is (= "2025-06-18" (get-in hello ["result" "protocolVersion"])))
    (is (= #{"look" "annotate" "clear" "click" "type" "press" "screenshot"}
           (set (map #(get % "name") (get-in listed ["result" "tools"])))))
    (is (= "failed" (get (body (get looked "result")) "status")))
    (is (= "screenshots-off" (get (body (get pictured "result")) "refusal")))))
