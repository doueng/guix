(ns varv.proofroom-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [varv.hermetic :as hermetic]
            [varv.limits :as limits]
            [varv.proofroom :as pr]
            [varv.super :as super]
            [varv.super.model :as model]
            [varv.web :as web]
            [varv.web-assets :as assets]))

(use-fixtures :once hermetic/fixture)

(deftest choice-contract-and-parsers-invariants
  (testing "project inference and human slugify strip machine noise"
    (is (= "jjui" (pr/infer-project "alt+j should scroll preview in jjui")))
    (is (= "oilfm" (pr/infer-project "[U54] removed oilfm from launcher")))
    (is (= "guix" (pr/infer-project "fix guile switch warnings")))
    (is (= "fix-guile-switch-warnings" (pr/slugify "[T1084] Fix Guile switch warnings!"))))

  (testing "compress-question always respects <= 15 words"
    (is (= "Short question?" (pr/compress-question "Short question?")))
    (let [long-q (str/join " " (map #(str "word" %) (range 1 35)))
          shortened (pr/compress-question long-q)]
      (is (<= (count (str/split shortened #"\s+")) 15))
      (is (str/ends-with? shortened "…"))))

  (testing "parse-blast parses real jj diff --stat output"
    (let [stat (str " projects/varv/src/varv/acp.clj | 10 +++++++---\n"
                    " desktop/bin/bazel              | 18 +++++++++++++++++-\n"
                    " 2 files changed, 24 insertions(+), 4 deletions(-)\n")
          parsed (pr/parse-blast stat)]
      (is (= 24 (:adds parsed)))
      (is (= 4 (:dels parsed)))
      (is (= 2 (count (:blast parsed))))
      (is (= "projects/varv/src/varv/acp.clj" (:file (first (:blast parsed)))))))

  (testing "model :ask! enforces Choice Contract metadata cleanly"
    (let [s0 {:counters {:threads 1 :workers 1 :asks 0}
              :threads {"T1" {:id "T1" :title "Test" :worker "W1" :asks-version 0}}
              :workers {"W1" {:id "W1" :thread "T1" :state :working}}
              :asks {}}
          ok (model/decide* s0 {:command :ask!
                                :args {:thread "T1" :worker "W1" :kind :question
                                       :text "Fail over to Gemini after 90s?"
                                       :options [{:id "yes" :label "Fail over"} {:id "wait" :label "Wait"}]
                                       :recommended "yes" :default "yes" :ttl-s 1800
                                       :reversibility :undoable
                                       :assumptions ["Keep local jj sandbox untouched"]}})
          data (get-in ok [:events 0 :data])]
      (is (= :undoable (:reversibility data)))
      (is (= "yes" (:default data)))
      (is (= 1800 (:ttl-s data)))
      (is (= ["Keep local jj sandbox untouched"] (:assumptions data)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"reversibility"
                            (model/decide* s0 {:command :ask!
                                               :args {:thread "T1" :worker "W1" :kind :question
                                                      :text "Bad rev?" :reversibility :bogus}})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #":default"
                            (model/decide* s0 {:command :ask!
                                               :args {:thread "T1" :worker "W1" :kind :question
                                                      :text "Bad def?"
                                                      :options [{:id "a" :label "A"}]
                                                      :default "missing"}})))))

  (testing "quota failover switches model family once and never ping-pongs"
    (let [pol {:quota-failover true
               :worker-models ["claude/claude-opus-5-6" "agy/gemini-4-neon-high"]}
          s0 {:counters {:outbox 0}
              :workers {"W1" {:id "W1" :thread "T1" :state :working :conversation "super-W1"
                              :model "claude/claude-opus-5-6"}}
              :outbox {}}
          r1 (model/decide* s0 {:command :limit-hit! :policy pol
                                :args {:subject "W1" :at 1000 :until 9000 :window "5-hour" :text "hit"}})
          ev1 (first (:events r1))]
      (is (= "agy/gemini-4-neon-high" (limits/failover-model "claude/claude-opus-5-6" pol)))
      (is (= "claude/claude-opus-5-6" (limits/failover-model "agy/gemini-4-neon-high" pol)))
      (is (= :worker-failed-over (:kind ev1)))
      (is (= "agy/gemini-4-neon-high" (get-in ev1 [:data :to])))
      (let [s1 (model/fold* s0 ev1)
            r2 (model/decide* s1 {:command :limit-hit! :policy pol
                                  :args {:subject "W1" :at 2000 :until 9000 :window "5-hour" :text "hit again"}})]
        (is (= :session-paused (get-in r2 [:events 0 :kind])) "second limit pauses instead of ping-ponging")))))

(deftest proofroom-assets-and-strict-csp-contract
  (let [html-entry (assets/lookup "/proofroom")
        css-entry (assets/lookup "/proofroom.css")
        js-entry (assets/lookup "/proofroom.js")
        wasm-entry (assets/lookup "/proofroom_safety.wasm")]
    (is (some? html-entry))
    (is (some? css-entry))
    (is (some? js-entry))
    (is (some? wasm-entry))
    (is (= "application/wasm" (:type wasm-entry)))
    (let [html (String. ^bytes (:bytes html-entry) "UTF-8")
          js (String. ^bytes (:bytes js-entry) "UTF-8")]
      (is (re-find #"/proofroom\.css\?v=" html) "CSS is cache-busted")
      (is (re-find #"/proofroom\.js\?v=" html) "JS is cache-busted")
      (is (not (str/includes? html "style=")) "strict CSP: zero inline styles in HTML")
      (is (not (str/includes? html "onclick=")) "strict CSP: zero inline handlers in HTML")
      (is (not (str/includes? js "style=\"")) "strict CSP: zero inline styles in JS"))))

(deftest differential-malm-wasm-matches-clojure-safety-kernel-exhaustively
  (let [wasm-bytes (:bytes (assets/lookup "/proofroom_safety.wasm"))
        tmp (str (fs/create-temp-file {:prefix "proofroom-safety-" :suffix ".wasm"}))
        node (some-> (fs/which "node") str)
        verdict->code {:allow 0 :need-seal 1 :deny-frozen 2 :deny-inferred-cap 3 :deny-unbound 4}
        glyph->code {:hidden 0 :ripe 1 :choice 2 :fire 3}]
    (try
      (fs/write-bytes tmp wasm-bytes)
      (when node
        (let [script (str "const fs = require('fs');"
                          "const bytes = fs.readFileSync(process.argv[1]);"
                          "WebAssembly.instantiate(bytes, {}).then(({instance}) => {"
                          "  const e = instance.exports;"
                          "  const land = [];"
                          "  for (let t=0; t<5; t++) for (let o=0; o<2; o++) for (let s=0; s<2; s++) for (let h=0; h<2; h++) for (let f=0; f<2; f++)"
                          "    land.push([t,o,s,h,f,e.may_land(t,o,s,h,f)]);"
                          "  const glyph = [];"
                          "  for (const [r,c,f] of [[0,0,0],[3,0,0],[0,2,0],[3,2,0],[0,0,1],[3,2,1]])"
                          "    glyph.push([r,c,f,e.glyph_state(r,c,f)]);"
                          "  console.log(JSON.stringify({land, glyph}));"
                          "});")
              {:keys [exit out err]} (p/shell {:out :string :err :string :continue true} node "-e" script tmp)
              res (do (is (zero? exit) err) (json/parse-string out true))]
          (is (= 80 (count (:land res))))
          (doseq [[t o s h f wcode] (:land res)]
            (let [ccode (verdict->code (pr/safety-verdict {:tier t
                                                           :origin (if (zero? o) :owner :inferred)
                                                           :sealed? (= 1 s)
                                                           :hash-bound? (= 1 h)
                                                           :frozen? (= 1 f)}))]
              (is (= wcode ccode) (str "mismatch on " [t o s h f]))))
          (doseq [[r c f gcode] (:glyph res)]
            (is (= gcode (glyph->code (pr/glyph-state r c f))) (str "glyph mismatch on " [r c f])))))
      (finally
        (fs/delete-if-exists tmp)))))

(defn- body-stream [m]
  (java.io.ByteArrayInputStream. (.getBytes (json/generate-string m) "UTF-8")))

(deftest proofroom-http-real-boundary-flow
  (let [tmp (str (fs/create-temp-dir {:prefix "proofroom-test"}))
        super-dir (str (fs/path tmp "super"))
        conv-dir (str (fs/path tmp "convs"))
        _ (fs/create-dirs super-dir)
        _ (fs/create-dirs conv-dir)
        srv (super/start! {:dir super-dir :policy {:router-enabled false :projects {"guix" {:repo tmp}}}
                           :spawn (fn [& _] {:ok true})})
        app (web/handler conv-dir (constantly "owner@ts") super-dir (constantly []) (constantly {"guix" tmp}) (str (fs/path tmp "utkik")))
        req (fn [method uri & [body headers]]
              (let [[path qs] (str/split uri #"\?" 2)
                    r (app (cond-> {:request-method method :uri path
                                    :headers (merge {"tailscale-user-login" "owner@ts"
                                                     "host" "box.ts.net:8443"
                                                     "origin" "https://box.ts.net:8443"
                                                     "content-type" "application/json"}
                                                    headers)}
                             qs (assoc :query-string qs)
                             body (assoc :body (body-stream body))))]
                (if (instance? java.io.InputStream (:body r))
                  (assoc r :body (slurp (:body r)))
                  r)))
        parse #(json/parse-string (:body %) true)]
    (try
      (testing "rejects non-owner and cross-origin POSTs"
        (is (= 403 (:status (req :get "/api/proofroom/state" nil {"tailscale-user-login" "stranger@ts"}))))
        (is (= 403 (:status (req :post "/api/proofroom/capture" {:text "hi"} {"origin" "https://evil.example"})))))

      (testing "serves /proofroom HTML with CSP"
        (let [r (req :get "/proofroom")]
          (is (= 200 (:status r)))
          (is (str/includes? (get-in r [:headers "Content-Security-Policy"]) "script-src 'self'"))))

      (testing "capture -> state projection -> land end-to-end"
        (let [c (req :post "/api/proofroom/capture" {:text "Fix preview flicker in jjui" :workflow "quick"})
              cd (parse c)
              tid (:thread cd)]
          (is (= 202 (:status c)) (:body c))
          (is (re-matches #"T\d+" (str tid)))
          (let [st (req :get "/api/proofroom/state")
                sd (parse st)
                item (first (filter #(= tid (:id %)) (:items sd)))]
            (is (= 200 (:status st)))
            (is (some? item))
            (is (= "jjui" (:project item)))
            (is (= "fix-preview-flicker-in-jjui" (:slug item))))
          (let [d (req :get (str "/api/proofroom/diff?id=" tid))]
            (is (= 200 (:status d)))
            (is (= tid (:id (parse d)))))
          (let [cd-res (req :post "/api/proofroom/capture" {:text "Design new cache" :co_design true})]
            (is (= 202 (:status cd-res)))
            (is (true? (:co_design (parse cd-res)))))
          (let [l (req :post "/api/proofroom/land" {:thread tid})]
            (is (= 202 (:status l)) (:body l)))
          (testing "a stated approve needs an open review and names what it approves"
            (let [none (req :post "/api/proofroom/land" {:thread tid :action "approve" :ask "A404"
                                                         :revision "abcd1234" :evidence-sha "e1"})]
              (is (= 409 (:status none)) (:body none))
              (is (= "stale" (:code (parse none))))))
          (testing "what the native client used is gone: its token, its routes, and the page-only freeze"
            (let [tok (str/trim (slurp (str (fs/path super-dir "token"))))]
              (is (= 403 (:status (app {:request-method :get :uri "/api/proofroom/state" :headers {"x-varv-token" tok}})))
                  "the controller's token is not a way into the web app"))
            (is (= 404 (:status (req :get (str "/api/proofroom/chat?id=" tid)))))
            (is (= 404 (:status (req :get (str "/api/proofroom/xray?id=" tid)))))
            (is (= 404 (:status (req :post "/api/proofroom/freeze" {:frozen true}))))
            (is (= 404 (:status (req :post "/api/proofroom/unland" {:thread tid})))))
          (testing "the deck carries no verdicts it did not get from anywhere"
            (let [st (parse (req :get "/api/proofroom/state"))]
              (is (seq (:items st)))
              (is (not-any? #(or (contains? % :checks) (contains? % :healed) (contains? % :brief)) (:items st)))
              (is (not (contains? st :frozen)))
              (is (not (contains? st :pulse)))))
          (testing "a stated archive archives"
            (let [a (req :post "/api/proofroom/land" {:thread tid :action "archive"})]
              (is (= 202 (:status a)) (:body a))
              (is (= "archived" (:action (parse a))))))))
      (finally
        (super/stop! srv)
        (fs/delete-tree tmp)))))

(deftest land-plan-does-what-the-caller-said
  (let [review {:id "A7" :kind :review :state :open :revision "abcd1234" :evidence-sha "e1"}
        question {:id "A8" :kind :question :state :open}]
    (testing "a stated archive never approves, even with a review open"
      (is (= {:op :archive} (pr/land-plan {:action "archive"} [review])))
      (is (= {:op :archive} (pr/land-plan {:action "archive" :ask "A7" :revision "abcd1234"} [review]))))
    (testing "a stated approve approves only the review it names, as the caller saw it"
      (is (= {:op :approve :ask review :revision "abcd1234" :evidence-sha "e1"}
             (pr/land-plan {:action "approve" :ask "A7" :revision "abcd1234" :evidence-sha "e1"} [question review])))
      (is (= {:op :approve :ask review :revision "old00000" :evidence-sha "e0"}
             (pr/land-plan {:action "approve" :ask "A7" :revision "old00000" :evidence-sha "e0"} [review]))
          "what the caller saw is passed on, so the controller refuses it as stale")
      (is (= :stale (:error (pr/land-plan {:action "approve" :ask "A8" :revision "r" :evidence-sha "e"} [question review]))))
      (is (= :stale (:error (pr/land-plan {:action "approve" :revision "r" :evidence-sha "e"} [review]))))
      (is (= :deny-unbound (:error (pr/land-plan {:action "approve" :ask "A7"} [review]))))
      (is (= :deny-unbound (:error (pr/land-plan {:action "approve" :ask "A7" :revision "abcd1234"} [review])))))
    (testing "a request that does not say is read as before"
      (is (= {:op :approve :ask review :revision "abcd1234" :evidence-sha "e1"} (pr/land-plan {} [question review])))
      (is (= {:op :archive} (pr/land-plan {} [question])))
      (is (= {:op :archive} (pr/land-plan {:ask "A8"} [question review]))))))

(deftest the-server-reading-of-a-tier-is-the-floor
  (is (= 3 (pr/effective-tier "L0" "L3")) "a caller cannot talk an L3 down")
  (is (= 3 (pr/effective-tier nil "L3")))
  (is (= 2 (pr/effective-tier nil "L2")))
  (is (= 4 (pr/effective-tier "L4" "L2")) "a caller may ask for more care")
  (is (= :need-seal (pr/safety-verdict {:tier (pr/effective-tier "L1" "L3") :origin :owner
                                        :sealed? false :hash-bound? true :frozen? false}))))

(deftest project-thread-handles-vector-workers-and-asks-regression
  (let [row {:id "T1071" :title "Fix iphone input" :summary "W1340 done, landed ppxpnltu" :status :done}
        det {:id "T1071" :title "Fix iphone input" :summary "W1340 done, landed ppxpnltu"
             :workers [{:id "W1340" :state :done :workflow :change :landed "ppxpnltukpromvkx"}]
             :asks [{:id "A1" :seq 1 :state :open :kind :question :text "Ship this now?"
                     :options [{:id "y" :label "Yes"}]}]}
        proj (pr/project-thread row det {} {})]
    (is (= "T1071" (:id proj)))
    (is (= "ppxpnltu" (:jj proj)))
    (is (= "choice" (:kind proj)))))
