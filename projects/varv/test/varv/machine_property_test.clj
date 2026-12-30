(ns varv.machine-property-test
  "The phone's promise: it always says truly whether anyone is logged in
  at the laptop, a login or reboot happens only through one approved `biogate
  exec` at a time, and what biogate answers is what the phone shows. Random
  walks over the HTTP API run beside a pure model of the laptop; a stub biogate
  executable approves, refuses or keeps waiting as the walk says."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest use-fixtures]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [org.httpkit.server :as server]
            [varv.hermetic :as hermetic :refer [wait-for]]
            [varv.machine :as machine]
            [varv.props :as props]
            [varv.super.client :as client]
            [varv.web :as web]))

(use-fixtures :once hermetic/fixture)

(def ^:private scenes
  "What elogind's files hold in each situation, and what the phone should say."
  {:nobody {:user "STATE=lingering\n" :says "login-screen"}
   :nobody-blank {:user "STATE=lingering\nDISPLAY=\n" :says "login-screen"}
   :desktop {:user "STATE=active\nDISPLAY=c2\n" :says "logged-in"
             :sessions {"c2" "STATE=active\nREMOTE=0\nTYPE=wayland\nCLASS=user\n"}}
   :desktop-on-another-vt {:user "STATE=online\nDISPLAY=c2\n" :says "logged-in"
                           :sessions {"c2" "STATE=online\nREMOTE=0\nTYPE=wayland\nCLASS=user\n"}}
   :only-ssh {:user "STATE=active\nDISPLAY=c5\n" :says "login-screen"
              :sessions {"c5" "STATE=active\nREMOTE=1\nTYPE=tty\nCLASS=user\n"}}
   :session-just-ended {:user "STATE=closing\nDISPLAY=c9\n" :says "login-screen"}
   :greeter {:user "STATE=active\nDISPLAY=c1\n" :says "login-screen"
             :sessions {"c1" "STATE=active\nREMOTE=0\nTYPE=wayland\nCLASS=greeter\n"}}
   :no-user {:user nil :says "unknown"}})

(def ^:private start
  {:scene :nobody :missing #{} :health true :op nil :calls [] :logs {} :file? false})

(defn- waiting? [w] (= "awaiting-approval" (get-in w [:op :status])))

(defn- end-op
  "World W after its op's biogate exits as ANSWER says."
  [w {:keys [approve? text]}]
  (let [kind (get-in w [:op :kind])]
    (if approve?
      (-> (assoc-in w [:op :status] "ok")
          (assoc-in [:logs kind] (str "root-helper: " kind " call " (count (:calls w)))))
      (update w :op assoc :status "failed" :error (str/trim text)))))

(defn- step
  "The laptop as a pure model: the world after COMMAND, with :reply the statuses
  the API may give and :seen the labels it reached. Any reason that applies may
  be the one a refusal names."
  [{:keys [scene missing] :as w} [verb & args]]
  (let [w (assoc w :reply nil :seen #{} :starts? false)]
    (case verb
      :scene (assoc w :scene (first args))
      :health (assoc w :health (first args))
      :lose (update w :missing conj (first args))
      :restore (update w :missing disj (first args))
      :answer (if (waiting? w)
                (assoc (end-op w (first args))
                       :seen #{(if (:approve? (first args)) :approved-after-a-wait :refused-after-a-wait)})
                w)
      :ask
      (let [[kind from answer] args
            login? (= "login" kind)
            in? (= "logged-in" (:says (scenes scene)))
            biogate? (not (missing :pubkey))
            reasons (cond-> #{}
                      (and login? in?) (conj [409 :already-logged-in])
                      (and login? (not biogate?)) (conj [503 :no-helper])
                      (and biogate? (some missing [:socket :bin])) (conj [503 :no-helper])
                      (and biogate? (waiting? w)) (conj [409 :busy])
                      (and (not biogate?) (not login?) (missing :requests)) (conj [503 :no-helper]))]
        (cond (= :elsewhere from) (assoc w :reply #{403} :seen #{:cross-origin})
              (= :get from) (assoc w :reply #{405})
              (seq reasons) (assoc w :reply (set (map first reasons)) :seen (set (map second reasons)))
              (not biogate?) (assoc w :reply #{202} :file? true :seen #{:request-file})
              :else
              (let [w (-> (assoc w :reply #{202} :starts? true
                                 :op {:kind kind :status "awaiting-approval" :error nil})
                          (update :calls conj kind)
                          (cond-> (and login? (= :only-ssh scene)) (update :seen conj :login-while-only-ssh)))]
                (cond (nil? answer) w
                      (:approve? answer) (update (end-op w answer) :seen conj :approved-at-once)
                      :else (update (end-op w answer) :seen conj :refused-at-once))))))))

(defn- shown
  "What GET /api/machine must say of world W."
  [{:keys [scene missing health op logs]}]
  (let [says (:says (scenes scene))
        biogate? (not (missing :pubkey))
        ready? (and biogate? (not-any? missing [:socket :bin]))]
    {:session-state says
     :session-display (when (= "logged-in" says) "c2")
     :biogate-active biogate?
     :passkey-enrolled (when (and biogate? (boolean? health)) health)
     :can-login (and ready? (= "login-screen" says))
     :can-reboot (if biogate? ready? (not (missing :requests)))
     :reboot-log (get logs "reboot")
     :login-log (get logs "login")
     :pending-op op}))

(def ^:private gen-answer
  (gen/let [approve? gen/boolean
            stream (gen/elements ["out" "err"])
            exit (gen/elements [1 2 77 255])
            text (gen/elements ["denied by phone" "  refused: rate limited\n\n" "nej tack \u2014 \u00e5\u00e4\u00f6\nline two" "%s \\n $HOME `id`"])]
    {:approve? approve? :stream stream :exit exit :text text}))

(def ^:private gen-ask
  (gen/let [kind (gen/elements ["login" "reboot"])
            from (gen/frequency [[12 (gen/return :page)] [1 (gen/return :elsewhere)] [1 (gen/return :get)]])
            answer (gen/one-of [(gen/return nil) gen-answer])]
    [:ask kind from answer]))

(def ^:private gen-thing (gen/elements [:pubkey :pubkey :socket :bin :requests]))

(def ^:private command-gens
  {:scene (gen/fmap #(vector :scene %) (gen/elements (vec (keys scenes))))
   :health (gen/fmap #(vector :health %) (gen/elements [true false :broken :garbage]))
   :lose (gen/fmap #(vector :lose %) gen-thing)
   :restore (gen/fmap #(vector :restore %) gen-thing)
   :answer (gen/fmap #(vector :answer %) gen-answer)})

(def ^:private gen-walk
  "Any scene may come first. Asks run through every walk; which other commands
  join, and how often, differs by walk, so some keep a helper lost and some
  never answer."
  (gen/let [scene (gen/one-of [(gen/elements [:nobody :only-ssh]) (gen/elements (vec (keys scenes)))])
            others (gen/set (gen/elements (into [:answer :answer] (keys command-gens))))
            weights (gen/vector (gen/choose 1 6) (count others))
            ask-weight (gen/choose 2 8)
            n (gen/frequency [[1 (gen/choose 1 6)] [2 (gen/choose 7 20)] [1 (gen/choose 21 50)]])
            commands (gen/vector (gen/frequency (into [[ask-weight gen-ask]]
                                                      (map (fn [w k] [w (command-gens k)]) weights others)))
                                 n)]
    (into [[:scene scene]] commands)))

(def ^:private stub
  "#!/bin/sh
cd \"$(dirname \"$0\")\"
printf '%s\\n' \"$*\" >> calls
n=$(wc -l < calls)
while [ ! -e \"answer-$n\" ]; do sleep 0.01; done
[ -e \"approve-$n\" ] && { echo \"root-helper: $7 call $n\" >> system.log; echo ok; exit 0; }
cat \"out-$n\"
cat \"err-$n\" >&2
exit \"$(cat \"answer-$n\")\"
")

(defn- answer!
  "Let the stub's call N end as ANSWER says; answer-N comes last, whole."
  [f n {:keys [approve? stream exit text]}]
  (when approve? (spit (f (str "approve-" n)) ""))
  (doseq [s ["out" "err"]] (spit (f (str s "-" n)) (if (= s stream) text "")))
  (spit (f "answer.part") (str exit))
  (fs/move (f "answer.part") (f (str "answer-" n))))

(defn- put-thing! [f thing]
  (case thing
    :pubkey (spit (f "pubkey") "key")
    :socket (spit (f "socket") "")
    :requests (fs/create-dirs (f "requests"))
    :bin (do (spit (f "biogate") stub) (fs/set-posix-file-permissions (f "biogate") "rwxr-xr-x"))))

(defn- lose-thing! [f thing]
  (fs/delete-tree (f (if (= :bin thing) "biogate" (name thing)))))

(defn- set-scene! [f scene]
  (let [{:keys [user sessions]} (scenes scene)]
    (fs/delete-tree (f "sessions"))
    (fs/create-dirs (f "sessions"))
    (if user (spit (f "user") user) (fs/delete-if-exists (f "user")))
    (doseq [[sid text] sessions] (spit (f (str "sessions/" sid)) text))))

(def ^:private owner {"tailscale-user-login" "owner@example.com" "host" "box.example.ts.net:8443"})

(defn- call! [app method uri headers]
  (let [{:keys [status body]} (app {:uri uri :request-method method :headers (merge owner headers)
                                    :body (java.io.ByteArrayInputStream. (.getBytes "{}"))})]
    [status (json/parse-string body true)]))

(defn- look
  "The API's machine in the model's terms."
  [m]
  (-> (select-keys m [:session-state :session-display :biogate-active :passkey-enrolled :can-login :can-reboot
                      :reboot-log :login-log :pending-op])
      (update :pending-op #(some-> % (dissoc :at)))))

(defn- calls [f] (if (fs/exists? (f "calls")) (str/split-lines (slurp (f "calls"))) []))

(defn- do!
  "COMMAND on the real API, after which the model is in world W: the reply."
  [{:keys [app f health]} w [verb & args]]
  (case verb
    :scene (set-scene! f (first args))
    :health (reset! health (first args))
    :lose (lose-thing! f (first args))
    :restore (put-thing! f (first args))
    :answer (when (seq (:seen w))
              (answer! f (count (:calls w)) (first args))
              (wait-for #(not= "awaiting-approval" (:status @machine/pending-op))))
    :ask (let [[kind from answer] args
               n (count (:calls w))]
           (when (and (:starts? w) answer) (answer! f n answer))
           (let [reply (binding [machine/*settle-ms* (if (and (:starts? w) answer) 20000 0)]
                         (call! app (if (= :get from) :get :post) (str "/api/machine/" kind)
                                (when-not (= :elsewhere from)
                                  {"origin" "https://box.example.ts.net:8443" "content-type" "application/json"})))]
             ;; A stub that has not begun yet would miss a binary the walk loses next.
             (when (:starts? w) (wait-for #(= n (count (calls f)))))
             reply))))

(defn- agrees?
  [{:keys [app f]} w reply]
  (let [want (shown w)
        [status m] (call! app :get "/api/machine" nil)
        line #(str "exec --action root_" % " --target " (f "socket") " --args " %)]
    (and (= 200 status)
         (= want (look (merge {:session-display nil} m)))
         (= (mapv line (:calls w)) (calls f))
         (= (:file? w) (fs/exists? (f "requests/reboot")))
         (or (nil? (:reply w))
             (and (contains? (:reply w) (first reply))
                  (or (not= 202 (first reply))
                      (= (:pending-op want) (:pending-op (look (second reply))))))))))

(defn- track-file
  "Losing the request directory loses the request in it."
  [w [verb thing]]
  (cond-> w (= [:lose :requests] [verb thing]) (assoc :file? false)))

(defn- walk-agrees? [health url commands]
  (let [dir (str (fs/create-temp-dir {:prefix "varv-machine"}))
        f #(str (fs/path dir %))
        env {:f f :health health
             :app (web/handler (f "agents") (constantly "owner@example.com") (client/super-dir))}]
    (reset! machine/pending-op nil)
    (reset! health (:health start))
    (run! #(put-thing! f %) [:pubkey :socket :bin :requests])
    (set-scene! f (:scene start))
    (try
      (binding [machine/*paths* {:requests (f "requests") :socket (f "socket") :log (f "system.log")
                                 :biogate-pubkey (f "pubkey") :biogate-bin (f "biogate") :biogate-health-url url
                                 :elogind-user (f "user") :elogind-sessions (f "sessions")}
                machine/*health-timeout-ms* 5000]
        (loop [w start [c & more] commands]
          (if (nil? c)
            true
            (let [w (track-file (step w c) c)
                  reply (do! env w c)]
              (run! props/reached! (:seen w))
              (if (agrees? env w reply) (recur w more) false)))))
      (finally
        (doseq [n (range 1 (inc (count (calls f)))) :when (not (fs/exists? (f (str "answer-" n))))]
          (answer! f n {:approve? false :stream "out" :exit 1 :text "over"}))
        (wait-for #(not= "awaiting-approval" (:status @machine/pending-op)))
        (fs/delete-tree dir)))))

(def ^:private claims
  #{:approved-after-a-wait :refused-after-a-wait :approved-at-once :refused-at-once :already-logged-in
    :busy :no-helper :request-file :login-while-only-ssh :cross-origin})

(defn model-misses
  "How many of SEEDS runs of TRIALS walks miss each claim, on the model alone:
  (model-misses 1000 60)."
  [seeds trials]
  (let [walk-of (fn [commands]
                  (run! #(run! props/reached! (:seen %)) (reductions step start commands))
                  true)]
    (update-vals (:misses (props/audit-reach trials (prop/for-all [commands gen-walk] (walk-of commands)) claims
                                             :seeds seeds))
                 count)))

(deftest property-the-phone-sees-and-moves-the-laptop-as-biogate-allows
  (let [health (atom true)
        stub-server (server/run-server
                     (fn [_] (case @health
                               :broken {:status 500 :body ""}
                               :garbage {:status 200 :body "<html>"}
                               {:status 200 :body (json/generate-string {:status "ok" :passkey_enrolled @health :pending false})}))
                     {:ip "127.0.0.1" :port 0 :legacy-return-value? false})
        url (str "http://127.0.0.1:" (server/server-port stub-server) "/health")]
    (try
      (props/check "the phone sees and moves the laptop as biogate allows" 60
                   (prop/for-all [commands gen-walk] (walk-agrees? health url commands))
                   :reach claims)
      (finally (server/server-stop! stub-server)))))
