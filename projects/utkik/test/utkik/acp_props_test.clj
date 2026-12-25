(ns utkik.acp-props-test
  "Properties of utkik.acp (pure ACP) and of the single-writer owner checks,
  each against a small model of its own. Soak: UTKIK_PROPS_SCALE=20 snabb
  test/run.clj utkik.acp-props-test."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [utkik.acp :as acp]
            [utkik.conn.agy :as agy]
            [utkik.conn.agy-hook :as hook]
            [utkik.props :as props]))


(def ^:private g-text
  (gen/frequency [[3 (gen/elements ["" "a" "Hello world" "Är det klart? 🚀" "✓✓ åäö" "line\nbreak" "tab\t\"quote\""])]
                  [1 gen/string]
                  [1 (gen/fmap #(apply str (repeat % "x")) (gen/choose 0 300))]]))

(def ^:private g-msg
  (gen/one-of [(gen/fmap (fn [[id m t]] (acp/request-msg id m {:text t})) (gen/tuple gen/nat (gen/elements ["session/prompt" "fs/read_text_file"]) g-text))
               (gen/fmap (fn [t] (acp/notification-msg "session/update" {:update {:content {:text t}}})) g-text)
               (gen/fmap (fn [[id t]] (acp/result-msg id {:stopReason t})) (gen/tuple gen/nat g-text))
               (gen/fmap (fn [id] (acp/error-msg id acp/method-not-found "no")) gen/nat)]))

(defn- feed-all
  "Feeds BYTES to a fresh framer cut at CUTS with line cap CAP: {:lines
  :overflow}."
  [^bytes bytes cuts cap]
  (let [ps (distinct (sort (conj (mapv #(mod % (inc (alength bytes))) cuts) (alength bytes))))]
    (reduce (fn [{:keys [framer lines]} [a b]]
              (let [{fr :framer ls :lines o :overflow} (acp/feed framer (java.util.Arrays/copyOfRange bytes (int a) (int b)) cap)]
                (if o (reduced {:lines (into lines ls) :overflow true}) {:framer fr :lines (into lines ls)})))
            {:framer acp/empty-framer :lines []}
            (partition 2 1 (cons 0 ps)))))

(deftest framing-round-trips-and-caps
  (props/check "NDJSON framing" 200 #{:cut-mid-line :cut-mid-char :overflow :at-cap}
               (prop/for-all [msgs (gen/vector g-msg 0 8)
                              cuts (gen/vector (gen/choose 0 3000) 0 12)
                              crlf gen/boolean
                              slack (gen/elements [-1 0 1 nil])]
                 (let [lines (map #(cond-> (acp/encode %) crlf (str/replace #"\n$" "\r\n")) msgs)
                       bytes (.getBytes ^String (apply str lines) "UTF-8")
                       ;; the framer counts a CR as part of its line
                       longest (reduce max 0 (map #(dec (alength (.getBytes ^String % "UTF-8"))) lines))
                       ;; the cap's boundary: one byte short of the longest line, exactly it, one past
                       cap (if slack (max 0 (+ longest slack)) acp/max-frame)
                       {:keys [lines overflow]} (feed-all bytes cuts cap)
                       ends (set (reductions + (map #(alength (.getBytes ^String % "UTF-8")) (map #(cond-> (acp/encode %) crlf (str/replace #"\n$" "\r\n")) msgs))))]
                   (doseq [c cuts :let [c (mod c (inc (alength bytes)))] :when (< 0 c (alength bytes))]
                     (when-not (ends c) (props/reached! :cut-mid-line))
                     (when (= 0x80 (bit-and 0xC0 (aget bytes c))) (props/reached! :cut-mid-char)))
                   (when (and slack (= 0 slack) (seq msgs)) (props/reached! :at-cap))
                   (if (and slack (neg? slack) (seq msgs))
                     (do (props/reached! :overflow)
                         (and overflow (every? #(<= (alength (.getBytes ^String % "UTF-8")) cap) lines)))
                     (and (not overflow)
                          (= (mapv #(assoc % :jsonrpc "2.0") (map #(json/parse-string (json/generate-string %) true) msgs))
                             (mapv (comp :msg acp/decode) lines))))))))


(def ^:private option-menu
  [{:optionId "ao" :name "Allow once" :kind "allow_once"}
   {:optionId "aa" :name "Always allow" :kind "allow_always"}
   {:optionId "ro" :name "Reject" :kind "reject_once"}
   {:optionId "ra" :name "Always reject" :kind "reject_always"}])

(def ^:private g-options
  (gen/fmap (fn [picks] (vec (distinct (map option-menu picks)))) (gen/vector (gen/choose 0 3) 0 4)))

(def ^:private g-perm-op
  (gen/frequency [[4 (gen/tuple (gen/return :ask) (gen/choose 1 6) (gen/elements ["s1" "s2"]) g-options)]
                  [5 (gen/tuple (gen/return :answer) (gen/choose 0 40) (gen/elements [:approve :dismiss]))]
                  [1 (gen/tuple (gen/return :cancel) (gen/elements ["s1" "s2"]))]
                  [1 (gen/return [:disconnect])]]))

(defn- model-outcome
  "What the owner's DECISION must send for OPTIONS, from the promise alone:
  approve is allow_once, dismiss reject_once, and anything missing or a
  cancel is cancelled."
  [decision options]
  (let [want ({:approve "allow_once" :dismiss "reject_once"} decision)
        o (first (filter #(= want (:kind %)) options))]
    (if o {:outcome {:outcome "selected" :optionId (:optionId o)}} {:outcome {:outcome "cancelled"}})))

(defn- permission-case
  "Requests agy holds, each shown as a card, answered by the owner on one of
  the cards (of this process or of one a disconnect ended), by a cancel of
  their session, or dropped by a disconnect. Every process numbers its
  requests from the same small range, as a restarted agy does. Each request
  gets at most one answer, only from a card of its own process, never an
  *_always option, and the one its decision names."
  [ops]
  (loop [[op & more] ops run 0 table {} sent {} cards []]
    (if-not op
      true
      (let [[kind a b c] op]
        (case kind
          :ask (if (or (contains? table a) (contains? sent [run a]))
                 (recur more run table sent cards)
                 (let [msg {:id a :method "session/request_permission" :params {:sessionId b :options c}}]
                   (recur more run (acp/hold table msg) sent (conj cards (acp/permission-card msg run)))))
          :answer
          (if (empty? cards)
            (recur more run table sent cards)
            (let [card (nth cards (mod a (count cards)))
                  {card-run :acp-run-id id :acp-request} (:stale-meta card)
                  req (acp/card-request card run (vals table))]
              (if (not= card-run run)
                (do (when req (throw (ex-info "a card of a dead process reached a live request" {:card card :req req})))
                    (when (contains? table id) (props/reached! :stale-id-reused))
                    (props/reached! :stale-swept)
                    (recur more run table sent cards))
                (let [[t' m] (if req (acp/answer-once table id) [table nil])]
                  (cond
                    (nil? m) (do (when (contains? sent [run id]) (props/reached! :never-double-answered))
                                 (recur more run t' sent cards))
                    :else
                   (let [options (get-in m [:params :options])
                         out (acp/permission-outcome b options)]
                     (when (contains? sent [run id]) (throw (ex-info "answered twice" {:id id})))
                     (when-not (= out (model-outcome b options)) (throw (ex-info "wrong outcome" {:out out :options options :decision b})))
                     (when (some #(and (= (get-in out [:outcome :optionId]) (:optionId %)) (str/ends-with? (:kind %) "always")) options)
                       (throw (ex-info "an always option was picked" {:out out})))
                     (when (and (= :approve b) (some #(= "allow_always" (:kind %)) options)) (props/reached! :never-allow-always))
                     (when (not= (acp/approved? out options) (boolean (and (= :approve b) (some #(= "allow_once" (:kind %)) options))))
                       (throw (ex-info "approved? disagrees" {:out out :options options})))
                     (props/reached! (if (= "cancelled" (get-in out [:outcome :outcome])) :cancelled ({:approve :approved :dismiss :dismissed} b)))
                     (recur more run t' (assoc sent [run id] out) cards)))))))
          :cancel (let [[t' ms] (acp/answer-session table a)]
                    (when-not (= (set (map :id ms)) (set (keep (fn [[id m]] (when (= a (get-in m [:params :sessionId])) id)) table)))
                      (throw (ex-info "cancel missed a request of its session" {:table table :answered ms})))
                    (when (some #(= a (get-in % [:params :sessionId])) (vals t'))
                      (throw (ex-info "a cancelled session still holds a request" {})))
                    (when (seq ms) (props/reached! :cancelled))
                    (recur more run t' (into sent (map (fn [m] [[run (:id m)] {:outcome {:outcome "cancelled"}}]) ms)) cards))
          :disconnect (do (when (seq table) (props/reached! :disconnected))
                          (recur more (inc run) {} sent cards)))))))

(deftest permissions-are-answered-once
  (props/check "permission answer-once" 300
               #{:approved :dismissed :cancelled :disconnected :stale-swept :stale-id-reused :never-double-answered :never-allow-always}
               (prop/for-all [ops (gen/let [n (gen/frequency [[3 (gen/choose 0 8)] [2 (gen/choose 9 40)]])]
                                    (gen/vector g-perm-op n))]
                 (permission-case ops))))


(deftest every-request-settles-once
  (props/check "pending RPC correlation" 200 #{:settled :unknown-id :disconnected}
               (prop/for-all [ops (gen/vector (gen/one-of [(gen/return [:issue])
                                                           (gen/tuple (gen/return :respond) (gen/choose 0 12))
                                                           (gen/return [:disconnect])])
                                              0 40)]
                 ;; model: the ids issued and not yet settled
                 (loop [[op & more] ops rpc acp/empty-rpc open #{} issued 0 settled #{}]
                   (if-not op
                     true
                     (case (first op)
                       :issue (let [[rpc' msg] (acp/issue rpc "session/prompt" {} {:n issued})]
                                (when (or (open (:id msg)) (settled (:id msg))) (throw (ex-info "id reused" {:id (:id msg)})))
                                (recur more rpc' (conj open (:id msg)) (inc issued) settled))
                       :respond (let [id (second op)
                                      [rpc' e] (acp/settle rpc {:id id :result {}})]
                                  (when-not (= (some? e) (contains? open id)) (throw (ex-info "settled what was not waiting" {:id id})))
                                  (props/reached! (if e :settled :unknown-id))
                                  (recur more rpc' (disj open id) issued (cond-> settled e (conj id))))
                       :disconnect (let [[rpc' es] (acp/settle-all rpc)]
                                     (when-not (= (count es) (count open)) (throw (ex-info "a waiting request was lost" {})))
                                     (when (seq es) (props/reached! :disconnected))
                                     (recur more rpc' #{} issued (into settled open)))))))))


(deftest restart-sweep-dismisses-only-dead-runs
  (props/check "restart sweep" 200 #{:stale-swept :live-kept :foreign-kept}
               (prop/for-all [threads (gen/vector (gen/vector (gen/elements [nil "r1:0" "r1:1" "r2:0"]) 0 4) 0 4)
                              live (gen/elements [nil "r1:0" "r1:1" "r2:0"])]
                 ;; a thread's card short ids are unique, as utkik numbers them
                 (let [views (map-indexed (fn [i cards]
                                            {:id (str "agy:t" i)
                                             :cards (map-indexed (fn [n rid] (cond-> {:short-id (str (inc n))} rid (assoc :stale-meta {:acp-run-id rid}))) cards)})
                                          threads)
                       swept (set (map (juxt (comp :thread :args) (comp :card :args)) (acp/sweep views live)))]
                   (every? (fn [[{:keys [id]} {:keys [short-id stale-meta]}]]
                             (let [rid (:acp-run-id stale-meta)
                                   want (and rid (not= rid live))]
                               (props/reached! (cond want :stale-swept rid :live-kept :else :foreign-kept))
                               (= (boolean want) (contains? swept [id short-id]))))
                           (for [v views c (:cards v)] [v c]))))))


(deftest titles-stay-once-named
  (props/check "title stability" 300 #{:named :kept :upgraded}
               (prop/for-all [incoming (gen/vector (gen/elements [nil "" "af1f477c" "First request" "Agy title" "Owner title" "Renamed"]) 1 12)
                              start (gen/elements [nil "af1f477c" "Owner title"])]
                 (let [fallbacks ["af1f477c" "First request"]
                       titles (reductions #(acp/stable-title %1 fallbacks %2) start incoming)]
                   ;; model: the first incoming name that is not a fallback is final
                   (loop [[t & ts] (rest titles) [in & ins] incoming prev start named (and start (not (some #{start} fallbacks)))]
                     (if-not in
                       true
                       (do (cond (and named (not= t prev)) (throw (ex-info "an established title changed" {:titles titles}))
                                 named (when-not (str/blank? in) (when (not= in prev) (props/reached! :kept)))
                                 (and (not (str/blank? in)) (not= t in)) (throw (ex-info "a fallback title was not replaced" {:titles titles}))
                                 (and (str/blank? in) (not= t prev)) (throw (ex-info "a blank name changed the title" {:titles titles})))
                           (when (and (not named) (not (str/blank? in)) (not (some #{in} fallbacks)))
                             (props/reached! (if (some #{prev} fallbacks) :upgraded :named)))
                           (recur ts ins t (or named (and (not (str/blank? in)) (not (some #{in} fallbacks))))))))))))

(deftest streamed-news-is-debounced-not-lost
  (props/check "session/update debounce" 200 #{:flushed :deferred :final-text}
               (prop/for-all [steps (gen/vector (gen/tuple (gen/elements [0 1 249 250 251 400 1000]) (gen/elements ["a" "bc" "" "\n" "🚀"])) 0 30)
                              debounce (gen/elements [0 1 250])]
                 (loop [[[dt text] & more] steps acc (acp/begin-turn 0) now 0 last-flush nil said ""]
                   (if-not dt
                     (do (when (= said (:text acc)) (props/reached! :final-text))
                         (= said (:text acc)))
                     (let [now (+ now dt)
                           acc (acp/fold-update acc {:sessionUpdate "agent_message_chunk" :content {:type "text" :text text}})
                           plan (acp/flush-plan acc now debounce)]
                       (cond (:flush plan)
                             (do (when (and last-flush (< (- now last-flush) debounce)) (throw (ex-info "flushed inside the window" {})))
                                 (props/reached! :flushed)
                                 (recur more (acp/flushed acc now) now now (str said text)))
                             (:at plan)
                             (do (when-not (> (:at plan) now) (throw (ex-info "a deferred flush is not later" {})))
                                 (props/reached! :deferred)
                                 (recur more acc now last-flush (str said text)))
                             :else (throw (ex-info "news with no plan" {:acc acc})))))))))

(deftest live-output-reflects-text-and-tools
  (props/check "acp live-output" 200 #{:empty :tools-only :text-only :text-and-tool}
               (prop/for-all [events (gen/vector
                                      (gen/one-of
                                       [(gen/fmap (fn [t] {:sessionUpdate "agent_message_chunk" :content {:type "text" :text t}})
                                                  (gen/elements ["hello " "world\n" "more" ""]))
                                        (gen/fmap (fn [t] {:sessionUpdate "tool_call" :title t})
                                                  (gen/elements ["read_file" "run_command" "edit_file"]))])
                                      0 20)]
                 (let [acc (reduce acp/fold-update (acp/begin-turn 0) events)
                       out (acp/live-output acc)
                       trimmed (some-> (:text acc) str/trim not-empty)]
                   (cond
                     (and (nil? trimmed) (empty? (:tools acc))) (do (props/reached! :empty) (nil? out))
                     (nil? trimmed) (do (props/reached! :tools-only)
                                        (and (string? out)
                                             (<= (count (:tools acc)) 12)
                                             (every? #(str/includes? out %) (:tools acc))))
                     (:tool acc) (do (props/reached! :text-and-tool)
                                     (= out (str trimmed "\n\n> running: " (:tool acc))))
                     :else (do (props/reached! :text-only)
                               (= out trimmed)))))))

(def ^:private g-file
  (gen/tuple (gen/elements ["/tmp/shot.png" "/tmp/my photo.JPG" "/srv/å#1.webp" "/tmp/say.mp3" "/tmp/notes.md" "/tmp/Makefile" "/tmp/a.b/core"])
             (gen/frequency [[3 (gen/fmap #(.getBytes ^String % "UTF-8") g-text)] [3 gen/bytes] [1 (gen/return nil)]])))

(deftest attachments-arrive-whole-or-as-links
  (props/check "prompt blocks for files" 300 #{:image :audio :text :binary-linked :unread-linked :not-offered}
               (prop/for-all [[path ^bytes buf] g-file
                              offered (gen/set (gen/elements [:image :audio :embeddedContext]))]
                 (let [{:keys [type] :as b} (acp/content-block (zipmap offered (repeat true)) path buf)
                       media (cond (re-find #"(?i)\.(png|jpg|webp)$" path) :image (str/ends-with? path ".mp3") :audio)
                       same? (fn [^bytes x] (java.util.Arrays/equals x buf))
                       uri->path #(when (re-matches #"file://[A-Za-z0-9/._~%*-]+" %) (java.net.URLDecoder/decode ^String (subs % 7) "UTF-8"))]
                   (case type
                     ("image" "audio")
                     (do (props/reached! (keyword type))
                         (and (= media (keyword type)) (offered media) (str/starts-with? (:mimeType b) (str type "/"))
                              (same? (.decode (java.util.Base64/getDecoder) ^String (:data b)))))
                     "resource"
                     (do (props/reached! :text)
                         (and (offered :embeddedContext) (nil? media) (= path (uri->path (get-in b [:resource :uri])))
                              (same? (.getBytes ^String (get-in b [:resource :text]) "UTF-8"))))
                     "resource_link"
                     (let [wanted (or media :embeddedContext)
                           round-trips (and buf (same? (.getBytes (String. buf "UTF-8") "UTF-8")))]
                       (props/reached! (cond (nil? buf) :unread-linked (not (offered wanted)) :not-offered :else :binary-linked))
                       (and (= path (uri->path (:uri b))) (str/ends-with? path (:name b))
                            ;; a link only when the content could not go
                            (or (nil? buf) (not (offered wanted))
                                (and (nil? media) (or (not round-trips) (some zero? buf)))))))))))

(deftest backoff-doubles-within-bounds
  (props/check "restart backoff" 100 #{:capped}
               (prop/for-all [n (gen/choose 0 70) base (gen/elements [1 50 1000]) cap (gen/elements [200 30000])]
                 (let [a (acp/backoff-ms n base cap) b (acp/backoff-ms (inc n) base cap)]
                   (when (= a cap) (props/reached! :capped))
                   (and (<= a b cap) (or (= b cap) (= b (* 2 a))) (or (pos? n) (= a (min base cap))))))))


(def ^:private agy-bin "/gnu/store/x-antigravity-cli-1.6.1/libexec/antigravity-cli/agy")

(defn- argv-of [form conv]
  (case form
    :bare [agy-bin]
    :bare-flags [agy-bin "--model" "m" "--mode" "auto"]
    :conversation [agy-bin "--conversation" conv]
    :acp [agy-bin "acp" "--process-per-session" "--dangerously-skip-permissions"]
    :print [agy-bin "-p" "hi"]
    :print= [agy-bin "--prompt=hi"]
    :shell ["/bin/sh" "-c" "utkik-agy-hook pre"]
    :hook ["/gnu/store/x-snabb/bin/snabb" "bin/utkik-agy-hook" "pre"]))

(defn- write-proc!
  "A fixture /proc/PID: cmdline, environ, and a stat whose command name
  holds spaces and parentheses, as real ones can."
  [dir pid {:keys [form conv ppid start token pane]}]
  (let [d (fs/path dir (str pid))]
    (fs/create-dirs d)
    (spit (str (fs/path d "cmdline")) (str (str/join "\u0000" (argv-of form conv)) "\u0000"))
    (spit (str (fs/path d "environ")) (str (str/join "\u0000" (cond-> ["HOME=/home/me"]
                                                                   token (conj (str "OSC7577_TOKEN=" token))
                                                                   pane (conj (str "KAJ_PANE=" pane))))
                                           "\u0000"))
    (spit (str (fs/path d "stat"))
          (str pid " (a (b) c) S " ppid " 1 1 0 -1 4194304 0 0 0 0 0 0 0 0 20 0 1 0 " start " 1000 10 0\n"))))

(def ^:private interactive #{:bare :bare-flags :conversation})

(def ^:private g-proc
  (gen/hash-map :form (gen/frequency [[3 (gen/elements [:bare :bare-flags])] [4 (gen/elements [:conversation :acp :print :print= :shell :hook])]])
                :conv (gen/elements ["c1" "c2"])
                :start (gen/choose 1 4)
                :token (gen/elements [nil "tok-1" "tok-2"])
                :pane (gen/elements [nil "1" "2"])))

(deftest kaj-owner-is-found-for-bare-agy
  (props/check "Kaj single-writer owner" 200 #{:bare-kaj-owner-detected :pid-reused :not-interactive :token-mismatch :none}
               (prop/for-all [[procs rec] (gen/let [procs (gen/vector g-proc 1 6)
                                                    ;; one past the last is a recorded pid that is gone
                                                    i (gen/choose 0 (count procs))
                                                   ;; the jump a hook recorded: pid index, start, token, pane; mostly a
                                                   ;; faithful record of process i, sometimes each field off
                                                    start (gen/frequency [[3 (gen/return (get-in procs [i :start] 1))] [1 (gen/choose 1 4)]])
                                                    token (gen/frequency [[3 (gen/return (get-in procs [i :token]))] [1 (gen/elements [nil "tok-1" "tok-2"])]])
                                                    pane (gen/frequency [[3 (gen/return (get-in procs [i :pane]))] [1 (gen/elements [nil "1" "2"])]])]
                                           [procs [i start token pane]])
                              conv (gen/elements ["c1" "c2"])]
                 (let [dir (str (fs/create-temp-dir {:prefix "utkik-proc"}))
                       ;; pids 100.., each the child of the one before, so they form one chain
                       ps (into {} (map-indexed (fn [i p] [(+ 100 i) (assoc p :ppid (if (zero? i) 1 (+ 99 i)))]) procs))
                       _ (doseq [[pid p] ps] (write-proc! dir pid p))
                       [ri rs rt rp] rec
                       j (cond-> {:kind :agy :conversation conv :agy-pid (+ 100 ri) :agy-start rs}
                           rt (assoc :kaj-token rt) rp (assoc :kaj-pane rp))
                       p (get ps (+ 100 ri))
                       ;; model: the recorded process, alive with that start, interactive, in that pane
                       recorded (when (and p (= rs (:start p)) (interactive (:form p)) rt rp (= rt (:token p)) (= rp (:pane p))) rp)
                       ;; model: an agy resumed on conv in a pane with the jump's token
                       resumed (some (fn [[_ q]] (when (and (= :conversation (:form q)) (= conv (:conv q)) rt (= rt (:token q)) (:pane q)) (:pane q)))
                                     (sort-by key ps))
                       want (or resumed recorded)
                       got (agy/live-kaj-owner dir conv j)
                       ;; the hook walks up from the deepest process to the nearest interactive agy
                       deepest (+ 99 (count procs))
                       anc (some (fn [pid] (let [q (get ps pid)] (when (interactive (:form q)) {:agy-pid pid :agy-start (:start q)})))
                                 (range deepest 99 -1))]
                   (props/reached! (cond (and recorded (not resumed) (#{:bare :bare-flags} (:form p))) :bare-kaj-owner-detected
                                         (and p (not= rs (:start p))) :pid-reused
                                         (and p (not (interactive (:form p)))) :not-interactive
                                         (and p rt (not= rt (:token p))) :token-mismatch
                                         :else :none))
                   (let [got-anc (hook/agy-ancestor dir deepest)]
                     (fs/delete-tree dir)
                     (and (= want got) (= anc got-anc)))))))
