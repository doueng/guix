(ns varv.web-test
  (:require [varv.hermetic :as hermetic :refer [wait-for]]
            [babashka.fs :as fs]
            [babashka.process]
            [varv.conversation]
            [varv.docs :as docs]
            [varv.explainer :as explainer]
            [varv.inbox :as inbox]
            [varv.super]
            [varv.super.client]
            [varv.transcript]
            [varv.web :as web]
            [varv.web.conversation :as conversation]
            [varv.web.markdown :as md]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [varv.props :as props]
            [varv.super.vents :as vents]))

(use-fixtures :once hermetic/fixture)

(def ^:private web-src-dir (str (fs/path (fs/parent (fs/parent (fs/parent *file*))) "src" "varv" "web")))

(deftest the-transcript-cache-keeps-the-32-read-last
  (let [root (fs/create-temp-dir {:prefix "varv-web-cache"})
        dirs (vec (for [i (range 40)] (doto (str (fs/path root (str "c" i))) fs/create-dirs (varv.transcript/append! {:role "user" :content (str "hi " i)}))))
        read (fn [d] (:content (first (#'web/messages-of d))))
        cache @#'web/cache]
    (reset! cache {})
    (run! read dirs)
    (read (nth dirs 8))
    (is (= "hi 0" (read (first dirs))) "an evicted transcript reads back from disk")
    (is (= 32 (count @cache)))
    (is (contains? @cache (nth dirs 8)) "a transcript read again stays")
    (is (not (contains? @cache (nth dirs 9))) "the one read longest ago goes")))

(def ^:private owner-headers
  {"tailscale-user-login" "owner@example.com"
   "host" "box.example.ts.net:8443"})

(defn- site []
  (let [root (str (fs/create-temp-dir {:prefix "varv-web"}))]
    {:root root
     :app (web/handler root (constantly "owner@example.com") (varv.super.client/super-dir))
     :dir #(str (fs/path root %))}))

(defn- live! [{:keys [dir]} id project]
  (let [d (dir id)]
    (fs/create-dirs d)
    (spit (str (fs/path d "agent.json"))
          (json/generate-string {:pid (.pid (java.lang.ProcessHandle/current)) :project project :busy false}))
    d))

(defn- get-json [{:keys [app]} uri & [query]]
  (let [{:keys [status body]} (app {:uri uri :request-method :get :headers owner-headers :query-string query})]
    [status (json/parse-string body true)]))

(defn- post-message [{:keys [app]} id text headers]
  (app {:uri (str "/api/agents/" id "/messages") :request-method :post
        :headers (merge owner-headers headers)
        :body (java.io.ByteArrayInputStream. (.getBytes (json/generate-string {:text text})))}))

(def ^:private from-page
  {"origin" "https://box.example.ts.net:8443" "content-type" "application/json"})

(deftest only-the-owner-through-tailscale-gets-in
  (let [{:keys [app] :as s} (site)]
    (live! s "a" "/work/site")
    (is (= 403 (:status (app {:uri "/api/agents" :request-method :get :headers {}}))))
    (is (= 403 (:status (app {:uri "/" :request-method :get
                              :headers {"tailscale-user-login" "guest@example.com"}}))))
    (is (= 200 (first (get-json s "/api/agents"))))))

(deftest a-post-from-another-site-is-refused
  (let [s (site)
        d (live! s "a" "/p")]
    (is (= 403 (:status (post-message s "a" "rm -rf" {"origin" "https://evil.example" "content-type" "application/json"}))))
    (is (= 403 (:status (post-message s "a" "rm -rf" {"content-type" "application/json"}))))
    (is (= 403 (:status (post-message s "a" "rm -rf" (assoc from-page "content-type" "text/plain")))))
    (is (empty? (inbox/pending d)))))

(deftest only-a-live-session-is-sent-to-but-any-saved-transcript-is-read
  (let [s (site)]
    (live! s "a" "/p")
    (varv.transcript/append! ((:dir s) "saved") {:role "user" :content "before"})
    (fs/create-dirs ((:dir s) "empty"))
    (is (= 404 (:status (post-message s "saved" "hi" from-page))))
    (is (= 404 (:status (post-message s ".." "hi" from-page))))
    (is (= [200 ["before"]] (update (get-json s "/api/agents/saved/messages") 1 #(mapv :text (:messages %))))
        "an ended Worker's transcript, linked from a thread, can be read")
    (is (= 404 (first (get-json s "/api/agents/empty/messages"))) "a folder without a transcript is not one")
    (is (= 404 (first (get-json s "/api/agents/..%2Fx/messages"))))
    (is (empty? (inbox/pending ((:dir s) "saved"))))))

(defn- router!
  [{:keys [dir]} n1 n2]
  (let [first-dir (dir "router")
        msg (fn [i] (if (even? i)
                      {:role "user" :content (str "[Mail 00000000" i "-o" i "] o" i " [phone] question " i)}
                      {:role "assistant" :content (str "answer " i)}))]
    (doseq [i (range n1)] (varv.transcript/append! first-dir (msg i)))
    (let [next-dir (varv.conversation/continue! first-dir "20261210-000000-000")]
      (doseq [i (range n1 (+ n1 n2))] (varv.transcript/append! next-dir (msg i)))
      next-dir)))

(deftest the-router-reads-newest-first-a-page-at-a-time-across-its-rollovers
  (let [s (site)
        _ (router! s 100 50)
        texts (fn [q] (let [[status body] (get-json s "/api/agents/router/messages" q)]
                        (is (= 200 status))
                        [(:total body) (mapv :i (:messages body))]))]
    (testing "the Router can be read while it is not running, as when it restarts"
      (is (= [150 (vec (range 70 150))] (texts nil)) "the last page spans both sessions"))
    (is (= [150 (vec (range 0 70))] (texts "before=70")) "scrolling back reaches the first session")
    (let [[_ {:keys [messages]}] (get-json s "/api/agents/router/messages" "after=146")]
      (is (= [{:i 146 :role "user" :origin "phone" :text "question 146"}
              {:i 147 :role "assistant" :text "answer 147" :calls []}]
             (take 2 messages))
          "the person's words come apart from the mail header and its origin"))))

(deftest a-mail-header-gives-its-origin
  (is (= {:origin "phone" :text "Try this https://x.example"}
         (web/mail-parts "[Mail 0000007008-o7008] o7008 [phone] Try this https://x.example")))
  (is (= {:origin "popup" :text "line one\nline two"}
         (web/mail-parts "[Mail 0000006321-o6321] o6321 [popup] line one\nline two")))
  (is (= {:origin "emacs" :text "old"} (web/mail-parts "o12 (Jev: request 0.93) [emacs] old")))
  (is (= {:text "[varv] a note"} (web/mail-parts "[varv] a note"))))

(deftest a-transcript-that-grows-is-read-only-from-where-it-was
  (let [s (site)
        d ((:dir s) "grows")
        f (varv.conversation/file d :messages)]
    (varv.transcript/append! d {:role "user" :content "one"})
    (is (= 1 (:total (second (get-json s "/api/agents/grows/messages")))))
    (spit f "{\"role\":\"assistant\",\"content\":\"two\"}\n{\"role\":\"assis" :append true)
    (is (= ["two"] (mapv :text (:messages (second (get-json s "/api/agents/grows/messages" "after=1")))))
        "a line still being written waits")
    (spit f "tant\",\"content\":\"three\"}\n" :append true)
    (is (= [2 3] ((juxt (comp :i first :messages) :total) (second (get-json s "/api/agents/grows/messages" "after=2")))))
    (is (= ["one" "two" "three"] (mapv :text (:messages (second (get-json s "/api/agents/grows/messages"))))))))

(deftest an-image-name-cannot-leave-the-conversation
  (let [{:keys [app] :as s} (site)]
    (live! s "a" "/p")
    (is (= 404 (:status (app {:uri "/api/agents/a/images/..%2Fagent.json" :request-method :get :headers owner-headers}))))
    (is (= 404 (:status (app {:uri "/api/agents/a/images/missing.jpg" :request-method :get :headers owner-headers}))))))

(deftest the-page-loads-with-a-content-security-policy
  (let [{:keys [app]} (site)
        {:keys [status headers body]} (app {:uri "/" :request-method :get :headers owner-headers})
        ops (app {:uri "/ops" :request-method :get :headers owner-headers})]
    (is (= 200 status))
    (is (str/includes? (slurp body) "(ns app"))
    (is (str/includes? (headers "Content-Security-Policy") "default-src 'none'"))
    (is (= 200 (:status ops)))
    (is (str/includes? (slurp (:body ops)) "(ns app"))))

(deftest pages-merge-into-one-ordered-conversation
  (let [m (fn [& is] (mapv (fn [i] {:i i}) is))
        merged (fn [held page] (map :i (:messages (conversation/merge-page {:messages held} {:messages page}))))]
    (testing "the first page" (is (= [5 6] (merged nil (m 5 6)))))
    (testing "newer" (is (= [5 6 7] (merged (m 5 6) (m 7)))))
    (testing "older" (is (= [3 4 5 6] (merged (m 5 6) (m 3 4)))))
    (testing "a racing poll" (is (= [5 6 7] (merged (m 5 6) (m 6 7)))))
    (testing "nothing new" (is (= [5 6] (merged (m 5 6) []))))))

(deftest markdown-never-makes-a-script-link-or-raw-html
  (is (= [[:p "[x](javascript:alert(1))"]] (md/render "[x](javascript:alert(1))")))
  (is (= [[:p "<img src=x onerror=alert(1)>"]] (md/render "<img src=x onerror=alert(1)>")))
  (is (= [[:p [:a {:href "https://a.example/b" :target "_blank" :rel "noopener noreferrer"} "b"]]]
         (md/render "[b](https://a.example/b)"))))

(deftest markdown-links-thread-and-worker-ids-and-keeps-paths-whole
  (is (= ["See " [:a.ref {:href "#T403"} "T403"] " and " [:a.ref {:href "#s/super-W560"} "W560"] "."]
         (md/inline "See T403 and W560.")))
  (is (= ["in " [:span.path "~/guix/Makefile"] ", not and/or or 1/2"]
         (md/inline "in ~/guix/Makefile, not and/or or 1/2")))
  (is (= [[:a.ref.path {:href "#doc/%2Fhome%2Fme%2Fdocs%2Fa.html"} "/home/me/docs/a.html"] "."]
         (md/inline "/home/me/docs/a.html."))
      "an explainer opens in the docs view")
  (is (= [[:code.path "/a/b"] " " [:code "x"]] (md/inline "`/a/b` `x`")))
  (is (= ["a/b/c then " [:span.path "/b/c"]] (md/inline "a/b/c then /b/c"))
      "a token is cut where it was found, not where its text first appears")
  (is (= ["W3C T12x"] (md/inline "W3C T12x")))
  (is (not (re-find #"\(\?<[=!]" (slurp (str (fs/path web-src-dir "markdown.cljc")))))
      "no lookbehind, which Safari before 16.4 cannot parse, so the whole page would not load"))

(deftest markdown-strips-trailing-sentence-punctuation-from-bare-urls
  (is (= [[:p "See "
           [:a {:href "https://a.example/b" :target "_blank" :rel "noopener noreferrer"} "https://a.example/b"]
           "."]]
         (md/render "See https://a.example/b.")))
  (is (= [[:p "Try "
           [:a {:href "https://a.example/b?x=1" :target "_blank" :rel "noopener noreferrer"} "https://a.example/b?x=1"]
           ", then check!"]]
         (md/render "Try https://a.example/b?x=1, then check!"))))

(defn- docs-site
  []
  (let [base (fs/create-temp-dir {:prefix "varv-web-docs"})
        page (fn [rel head]
               (let [f (fs/path base rel)]
                 (fs/create-dirs (fs/parent f))
                 (spit (str f) (str "<!doctype html><html><head>" head "</head><body><h1>First heading</h1></body></html>"))
                 (str (fs/real-path f))))]
    {:app (web/handler (str base) (constantly "owner@example.com") (varv.super.client/super-dir)
                       (constantly [(str (fs/path base "docs"))]))
     :base (str (fs/real-path base))
     :page page}))

(defn- view [{:keys [app]} path & [headers]]
  (app {:uri "/docs/view" :request-method :get :headers (merge owner-headers headers)
        :query-string (str "path=" (java.net.URLEncoder/encode (str path) "UTF-8"))}))

(def ^:private tag "<meta name=\"varv-doc\" content=\"T7\">")

(deftest the-docs-list-shows-tagged-pages-newest-first
  (let [{:keys [page] :as s} (docs-site)
        old (page "docs/old.html" (str "<title>Old &amp; wise</title><meta name=\"description\" content=\"Kept since then\">" tag))
        new (page "docs/deep/new.html" "<meta content=\"\" name=\"varv-doc\"><title>New</title>")]
    (page "docs/plain.html" "<title>Not an explainer</title>")
    (page "docs/notes.txt" tag)
    (page "outside/elsewhere.html" tag)
    (fs/set-last-modified-time old (java.nio.file.attribute.FileTime/fromMillis 1000))
    (let [[status docs] (get-json s "/api/docs")]
      (is (= 200 status))
      (is (= [new old] (map :path docs)) "only tagged .html under a root, newest first")
      (is (= {:title "Old & wise" :description "Kept since then" :thread "T7"}
             (select-keys (second docs) [:title :description :thread])))
      (is (= {:title "New" :description "First heading" :thread nil}
             (select-keys (first docs) [:title :description :thread])) "the first heading stands in for a description"))))

(deftest an-explainer-page-is-listed-in-docs-with-its-title-description-and-thread
  (let [{:keys [base] :as s} (docs-site)
        f (str (fs/path base "docs" "answer.html"))
        html (explainer/page {:title "Why <b> & \"q\"" :description "The short answer" :thread "T9"
                              :body "<p>Because.</p><svg viewBox='0 0 10 10'></svg>"})]
    (fs/create-dirs (fs/parent f))
    (spit f html)
    (let [[_ docs] (get-json s "/api/docs")]
      (is (= [{:path f :title "Why <b> & \"q\"" :description "The short answer" :thread "T9"}]
             (map #(select-keys % [:path :title :description :thread]) docs))))
    (is (str/includes? html "<p>Because.</p><svg") "the body is HTML, not escaped")
    (is (str/includes? html "width=device-width") "readable at phone width")
    (is (not (re-find #"(?i)(src|href)=['\"]?https?:|@import|url\(" html)) "no network resources")))

(deftest a-doc-is-served-as-sandboxed-html
  (let [{:keys [page] :as s} (docs-site)
        path (page "docs/a.html" (str "<title>A</title>" tag))
        {:keys [status headers body]} (view s path)]
    (is (= 200 status))
    (is (= "text/html; charset=utf-8" (headers "Content-Type")))
    (is (= "nosniff" (headers "X-Content-Type-Options")))
    (is (str/includes? (headers "Content-Security-Policy") "sandbox allow-scripts"))
    (is (str/includes? (slurp body) "<title>A</title>"))
    (is (= 403 (:status ((:app s) {:uri "/docs/view" :request-method :get :headers {}
                                   :query-string (str "path=" path)}))) "the tailnet owner only")))

(deftest only-a-listed-doc-is-served
  (let [{:keys [page base] :as s} (docs-site)
        outside (page "outside/secret.html" (str "<title>Secret</title>" tag))]
    (page "docs/a.html" (str "<title>A</title>" tag))
    (fs/create-sym-link (fs/path base "docs" "link.html") outside)
    (testing "outside the roots" (is (= 404 (:status (view s outside)))))
    (testing "climbing out of a root" (is (= 404 (:status (view s (str base "/docs/../outside/secret.html"))))))
    (testing "a link out of a root"
      (is (= 404 (:status (view s (str base "/docs/link.html")))))
      (is (not-any? #(= outside (:path %)) (second (get-json s "/api/docs")))))
    (testing "an untagged page" (is (= 404 (:status (view s (page "docs/plain.html" "<title>P</title>"))))))
    (testing "a tagged file that is not .html" (is (= 404 (:status (view s (page "docs/a.txt" tag))))))
    (testing "a relative path" (is (= 404 (:status (view s "docs/a.html")))))
    (testing "no path" (is (= 404 (:status ((:app s) {:uri "/docs/view" :request-method :get :headers owner-headers})))))
    (testing "a system file" (is (= 404 (:status (view s "/etc/passwd")))))))

(deftest odd-doc-names-list-as-json-and-serve
  (let [{:keys [page] :as s} (docs-site)
        names ["docs/with space.html" "docs/hash#and%25?q=1&x.html" "docs/åäö ünï 文档.html"
               "docs/quote\"back\\slash'.html" "docs/deep/dir with space/x.html"]
        paths (mapv #(page % (str "<title>" % " \u2028 \\u0000</title>" tag)) names)
        resp ((:app s) {:uri "/api/docs" :request-method :get :headers owner-headers})
        listed (json/parse-string (:body resp) true)]
    (is (= "application/json" (get-in resp [:headers "Content-Type"])))
    (is (= (set paths) (set (map :path listed))) "every odd name is listed, as valid JSON")
    (doseq [p paths]
      (is (= 200 (:status (view s p))) (str "served by its encoded path: " p)))))

(deftest a-huge-or-unreadable-doc-leaves-the-list-whole
  (let [{:keys [page base]} (docs-site)
        ok (page "docs/ok.html" (str "<title>Ok</title>" tag))
        huge (str (fs/path base "docs" "huge.html"))
        locked (page "docs/locked.html" (str "<title>Locked</title>" tag))]
    (spit huge (str "<!doctype html><html><head><title>Huge</title>" tag "</head><body>"))
    (with-open [f (java.io.RandomAccessFile. huge "rw")] (.setLength f (* 200 1024 1024)))
    (fs/set-posix-file-permissions locked "---------")
    (let [{:keys [out err]} (babashka.process/shell
                             {:out :string :err :string :continue true}
                             "snabb" "-Xmx64m" "--config" "bb.edn" "-e"
                             (str "(require 'varv.docs 'cheshire.core) (print (cheshire.core/generate-string (varv.docs/listing ["
                                  (pr-str (str (fs/path base "docs"))) "])))"))
          by-path (into {} (map (juxt :path :title)) (json/parse-string out true))]
      (is (= "Ok" (by-path ok)) err)
      (is (= "Huge" (by-path (str (fs/real-path huge)))) "a page larger than the heap is listed from its head")
      (is (not (contains? by-path locked)) "an unreadable file is left out, not a failure"))
    (fs/set-posix-file-permissions locked "rw-------")))

(deftest a-server-failure-is-still-json
  (let [app (web/handler (str (fs/create-temp-dir)) (constantly "owner@example.com") (varv.super.client/super-dir)
                         #(throw (ex-info "Array allocation too large." {})))
        {:keys [status headers body]} (app {:uri "/api/docs" :request-method :get :headers owner-headers})]
    (is (= 500 status))
    (is (= "application/json" (headers "Content-Type")))
    (is (str/includes? (:error (json/parse-string body true)) "Array allocation too large"))))

(deftest a-doc-in-tmp-is-temporary
  (is (:temporary (docs/read-doc "/tmp/x.html" tag)))
  (is (not (:temporary (docs/read-doc "/home/u/docs/x.html" tag))))
  (is (nil? (docs/read-doc "/tmp/y.html" "<title>untagged</title>"))))

(deftest a-doc-tagged-with-the-old-bbh-name-is-still-listed
  (is (= "T9" (:thread (docs/read-doc "/tmp/old.html" "<meta name=\"bbh-doc\" content=\"T9\">"))))
  (is (= "T7" (:thread (docs/read-doc "/tmp/new.html" tag)))))

(defn- start-super
  [& {:as opts}]
  (let [dir (str (fs/create-temp-dir {:prefix "varv-web-super"}))
        conversations (str (fs/create-temp-dir {:prefix "varv-web-super-conv"}))
        opened (atom nil)]
    (assoc (varv.super/start! (merge {:dir dir :conversations conversations :scan-ms 10
                                      :launch {:workspace! (fn [_ w] (str (fs/create-dirs (fs/path dir "ws" (:thread w)))))
                                               :open! (fn [spec] (reset! opened spec) "buf")
                                               :retire! (constantly nil) :release! (constantly nil)}}
                                     opts))
           ::opened opened)))

(defn- run-worker
  [c]
  (varv.super.client/call! (:dir c) {:command :start-worker! :args {:thread "T1" :workflow :investigation :brief "look" :repo (str (fs/home))}})
  (let [mailbox (fs/path (:conversations c) "super-W1" "mailbox")]
    (wait-for #(seq (fs/glob mailbox "*.json")))
    (doseq [f (fs/glob mailbox "*.json")] (fs/delete f))
    (wait-for #(= :done (get-in @(:state c) [:outbox "o1" :state])))
    (:token @(::opened c))))

(defn- with-super
  [f]
  (let [c (start-super)
        dir (:dir c)
        s (assoc (site) :app (web/handler (:conversations c) (constantly "owner@example.com") dir))
        call (fn [req] (varv.super.client/call! dir req))]
    (try (call {:command :thread! :args {:title "Herdr key for the thread picker"}})
         (let [token (run-worker c)]
           (call {:token token :command :ask! :args {:kind :question :text "Which key should open the inbox pane?"
                                                     :options [{:id "t" :label "Alt+Space t"} {:id "a" :label "Alt+Space a"}]
                                                     :recommended "t" :stopped true}}))
         (f s c (str (fs/path (:conversations c) "super-W1")))
         (finally (varv.super/stop! c)))))

(defn- post-super [{:keys [app]} uri body headers]
  (let [{:keys [status] :as r} (app {:uri uri :request-method :post :headers (merge owner-headers headers)
                                     :body (java.io.ByteArrayInputStream. (.getBytes (json/generate-string body)))})]
    [status (json/parse-string (:body r) true)]))

(deftest a-send-from-the-page-lands-in-the-workers-mailbox-once-and-a-stale-one-is-a-conflict
  (with-super
    (fn [s c root]
      (let [[_ t] (get-json s "/api/super/threads/T1")
            reply {:id "p-1" :asks-version (:asks-version t) :picks {:a1 "t"} :note ""}]
        (is (= 403 (first (post-super s "/api/super/threads/T1/reply" reply {}))) "a cross-origin POST is refused")
        (is (= [202 "p-1"] (post-super s "/api/super/threads/T1/reply" reply from-page)))
        (is (= [202 "p-1"] (post-super s "/api/super/threads/T1/reply" reply from-page)) "the retry is the same reply")
        (is (wait-for #(seq (fs/glob root "mailbox/*.json"))))
        (Thread/sleep 50)
        (is (= 1 (count (fs/glob root "mailbox/*.json"))))
        (let [[status body] (post-super s "/api/super/threads/T1/reply" (assoc reply :id "p-2") from-page)]
          (is (= 409 status))
          (is (= "stale" (:error body)))
          (is (= [] (:asks body)) "nothing is open any more"))
        (is (= [202 "T1"] (post-super s "/api/super/threads/T1/archive" {:id "a-1"} from-page)))
        (is (= ["archived"] (map :section (:sections (second (get-json s "/api/super/threads"))))))))))

(deftest the-page-and-the-inbox-share-one-draft-per-thread
  (with-super
    (fn [s c _]
      (let [dir (:dir c)
            call (fn [req] (varv.super.client/call! dir req))]
        (is (= [200 {:picks {:a1 "t"} :note "" :asks-version (:asks-version (second (get-json s "/api/super/threads/T1")))}]
               (post-super s "/api/super/threads/T1/draft" {:ask "a1" :option "t"} from-page)))
        (is (= 400 (first (post-super s "/api/super/threads/T1/draft" {:ask "a1" :option "zz"} from-page))) "an option the ask lacks")
        (is (= 400 (first (post-super s "/api/super/threads/T1/draft" {} from-page))) "neither a pick nor a note")
        (is (= 403 (first (post-super s "/api/super/threads/T1/draft" {:note "x"} {}))) "a cross-origin POST is refused")
        (call {:command :draft! :args {:thread "T1" :note "from emacs"}})
        (is (= {:picks {:a1 "t"} :note "from emacs"} (select-keys (:draft (second (get-json s "/api/super/threads/T1"))) [:picks :note])))
        (is (= 202 (first (post-super s "/api/super/threads/T1/discard-draft" {:id "dd-1"} from-page))))
        (is (nil? (:draft (second (get-json s "/api/super/threads/T1")))))))))

(deftest an-approval-from-the-page-is-accepted-once-and-a-stale-one-is-a-conflict
  (let [c (start-super)
        dir (:dir c)
        s (assoc (site) :app (web/handler (:conversations c) (constantly "owner@example.com") dir))
        call (fn [req] (varv.super.client/call! dir req))]
    (try
      (call {:command :thread! :args {:title "review"}})
      (let [token (run-worker c)
            a (:ok (call {:token token :command :ask! :args {:kind :review :text "Ship?" :revision "c068de11"}}))
            sha (:evidence-sha (first (:asks (second (get-json s "/api/super/threads/T1")))))
            body {:id "ap-1" :ask a :revision "c068de11" :evidence-sha (str sha)}]
        (is (= 400 (first (post-super s "/api/super/threads/T1/approve" (dissoc body :revision) from-page))))
        (is (= 409 (first (post-super s "/api/super/threads/T1/approve" (assoc body :id "ap-0" :revision "deadbeef") from-page))))
        (is (= [202 "ap-1"] (post-super s "/api/super/threads/T1/approve" body from-page)))
        (is (= 409 (first (post-super s "/api/super/threads/T1/approve" (assoc body :id "ap-2") from-page))) "approved once"))
      (finally (varv.super/stop! c)))))

(deftest the-page-and-the-inbox-share-what-has-been-read
  (with-super
    (fn [s c _]
      (varv.super.client/call! (:dir c) {:command :thread! :args {:title "another"}})
      (let [section #(some (fn [{:keys [section threads]}] (when (some (comp #{"T2"} :id) threads) section))
                           (:sections (second (get-json s "/api/super/threads"))))
            unread (fn [id] (:unread (first (filter #(= id (:id %)) (mapcat :threads (:sections (second (get-json s "/api/super/threads"))))))))]
        (is (= "new" (section)))
        (is (true? (unread "T2"))
            "a row says it is unread, so no view works it out")
        (is (= 403 (first (post-super s "/api/super/threads/T2/read" {} {}))) "a cross-origin POST is refused")
        (is (= [200 ["T2"]] (post-super s "/api/super/threads/T2/read" {} from-page)))
        (is (= "quiet" (section)) "opening it on the page marks it read")
        (is (false? (unread "T2")))
        (varv.super.client/call! (:dir c) {:command :read! :args {:threads ["T2"] :read false}})
        (is (= "new" (section)) "unread in Emacs shows on the page")))))

(deftest the-inbox-holds-the-order-the-page-showed
  (with-super
    (fn [s c _]
      (let [[_ first-read] (get-json s "/api/super/threads")]
        (is (= [["T1" "stopped"]] (:order first-read)))
        (varv.super.client/call! (:dir c) {:command :thread! :args {:title "another"}})
        (let [[_ held] (get-json s "/api/super/threads" "shown=T1:stopped")]
          (is (= 1 (:fresh held)))
          (is (= ["T1"] (mapv :id (mapcat :threads (:sections held))))))
        (is (= 2 (count (mapcat :threads (:sections (second (get-json s "/api/super/threads"))))))
            "without shown the page gets everything")))))

(deftest the-list-carries-what-its-rows-show-and-the-thread-the-rest
  (with-super
    (fn [s c _]
      (varv.super.client/call! (:dir c) {:command :thread! :args {:title "quiet one"}})
      (let [rows (into {} (map (juxt :id identity)) (mapcat :threads (:sections (second (get-json s "/api/super/threads")))))
            [_ t] (get-json s "/api/super/threads/T1")]
        (is (= "on-you" (get-in rows ["T1" :status])))
        (is (= "Which key should open the inbox pane?" (get-in rows ["T1" :line])) "a row waiting on you says why")
        (is (not (contains? (rows "T2") :line)) "a row that shows no line carries none")
        (is (every? #(empty? (select-keys % [:summary :history :asks :ask :resources :draft])) (vals rows)))
        (is (= "Herdr key for the thread picker" (get-in rows ["T1" :title])))
        (is (seq (:asks t)) "the thread's own request still has everything")))))

(deftest the-page-hears-each-change-of-the-controller-on-its-stream
  (let [c (start-super)
        port (+ 20000 (rand-int 20000))
        {:keys [stop]} (web/serve! {:conversations (:conversations c) :super-dir (:dir c) :port port
                                    :owner (constantly "owner@example.com")})
        open (fn [login & [qs]]
               (let [sock (doto (java.net.Socket. "127.0.0.1" (int port)) (.setSoTimeout 5000))
                     out (.getOutputStream sock)]
                 (.write out (.getBytes (str "GET /api/super/stream" (when qs (str "?" qs)) " HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                                             "tailscale-user-login: " login "\r\n\r\n")))
                 (.flush out)
                 (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream sock)))))
        head (fn [lines] (vec (take-while seq (repeatedly #(.readLine lines)))))]
    (try
      (is (str/includes? (first (head (open "guest@example.com"))) "403") "only the owner may listen")
      (let [lines (open "owner@example.com" "conv=super-W1")
            h (head lines)
            body-lines (fn [] (remove #(re-matches #"[0-9a-f]+" %) (repeatedly #(.readLine lines))))]
        (is (str/includes? (first h) "200"))
        (is (some #(re-find #"(?i)content-type: text/event-stream" %) h))
        (is (= "retry: 3000" (first (body-lines))))
        (varv.super.client/call! (:dir c) {:command :thread! :args {:title "heard"}})
        (is (= "event: changed" (first (remove str/blank? (body-lines)))) "a new thread reaches the page without a reload")
        (Thread/sleep 1000)
        (varv.transcript/append! (str (fs/path (:conversations c) "super-W1")) {:role "assistant" :content "said"})
        (is (= ["event: transcript" "data: super-W1"]
               (take 2 (drop-while #(not= "event: transcript" %) (remove str/blank? (body-lines)))))
            "what a watched Worker writes reaches the page without a poll"))
      (finally (stop) (varv.super/stop! c)))))

(deftest bad-inbox-requests-are-refused-and-a-stopped-controller-is-503
  (with-super
    (fn [s c _]
      (doseq [picks [[1 2] "a1" {:a1 3} {:a1 nil}]]
        (is (= 400 (first (post-super s "/api/super/threads/T1/reply" {:id "p-9" :asks-version 1 :picks picks} from-page)))
            (pr-str picks)))
      (doseq [verb ["dismiss" "archive"] id [nil 7]]
        (is (= 400 (first (post-super s (str "/api/super/threads/T1/" verb) (cond-> {} id (assoc :id id)) from-page)))
            (str verb " " (pr-str id))))
      (varv.super/stop! c)
      (is (= 503 (first (get-json s "/api/super/threads/T1"))) "opening a thread with the controller down"))))

(deftest the-page-can-ask-for-a-reboot-and-see-which-boot-it-is-in
  (let [{:keys [app] :as s} (site)
        m (str (fs/create-temp-dir {:prefix "varv-machine"}))
        f #(str (fs/path m %))
        post (fn [headers] (app {:uri "/api/machine/reboot" :request-method :post
                                 :headers (merge owner-headers headers)
                                 :body (java.io.ByteArrayInputStream. (.getBytes "{}"))}))]
    (spit (f "boot_id") "0b1e5f0a-1111\n")
    (spit (f "stat") "cpu  1 2 3\nbtime 1765530000\nprocesses 9\n")
    (spit (f "system.log") (str "2026-12-12T10:00:00 root-helper: reboot requested: auto-login armed, rebooting\n"
                                 "2026-12-12T10:01:00 messages: dns\n"))
    (binding [varv.machine/*paths* {:boot-id (f "boot_id") :stat (f "stat") :requests (f "requests") :log (f "system.log")}]
      (is (= [200 {:boot-id "0b1e5f0a-1111" :booted-at 1765530000 :can-reboot false :can-login false
                   :session-state "unknown" :biogate-active false :passkey-enrolled nil :login-log nil :pending-op nil
                   :reboot-log "2026-12-12T10:00:00 root-helper: reboot requested: auto-login armed, rebooting"}]
             (get-json s "/api/machine")))
      (is (= 503 (:status (post from-page))) "no root helper, no reboot")
      (fs/create-dirs (f "requests"))
      (is (= 403 (:status (post {}))) "not from the page")
      (is (= 405 (:status (app {:uri "/api/machine/reboot" :request-method :get :headers owner-headers}))))
      (is (not (fs/exists? (f "requests/reboot"))))
      (is (= 403 (:status (app {:uri "/api/machine/reboot" :request-method :post
                                :headers (merge (dissoc owner-headers "tailscale-user-login") from-page)})))
          "only the owner")
      (let [{:keys [status body]} (post from-page)]
        (is (= 202 status))
        (is (= "0b1e5f0a-1111" (:boot-id (json/parse-string body true))) "the boot to wait out")
        (is (fs/exists? (f "requests/reboot")) "the request the root helper acts on")))))

(deftest followups-batch-api-and-low-backlog-work-over-http
  (with-super
    (fn [s c _]
      (varv.super.client/call! (:dir c) {:command :file-followup!
                                         :args {:thread "T1" :title "Low item 1" :why "w" :brief "b" :severity :low}})
      (varv.super.client/call! (:dir c) {:command :file-followup!
                                         :args {:thread "T1" :title "Low item 2" :why "w" :brief "b" :severity :low}})
      (varv.super.client/call! (:dir c) {:command :file-followup!
                                         :args {:thread "T1" :title "Med item" :why "w" :brief "b" :severity :medium}})
      (let [[status body] (get-json s "/api/super/threads")]
        (is (= 200 status))
        (is (= ["f3"] (map :id (filter #(= "followup" (:kind %)) (:needs-you body)))))
        (is (= #{"f1" "f2"} (set (map :id (:backlog body))))))
      (is (= 202 (first (post-super s "/api/super/followups/f3/dismiss" {:id "d-1"} from-page))))
      (is (= 202 (first (post-super s "/api/super/followups/batch/dismiss" {:id "d-batch" :ids ["f1" "f2"]} from-page))))
      (let [[_ body] (get-json s "/api/super/threads")]
        (is (empty? (:backlog body)))
        (is (empty? (filter #(= "followup" (:kind %)) (:needs-you body))))))))

(def ^:private gen-vent
  "A line of vents.jsonl, without an id, as old entries are."
  (gen/let [text (gen/frequency [[4 (gen/elements ["slot held" "wf attest hung\non its check" "å 文档 🚀 fails" "SGTG v2 and v1.2 render blank" "\"quoted\" \\ path"])]
                                 [1 (gen/fmap #(apply str (repeat % "harness ")) (gen/elements [14 15 16 100]))]
                                 [1 (gen/fmap #(apply str (repeat % "x")) (gen/elements [119 120 121 160 161]))]])
            thread (gen/elements ["T1" "T1" nil])
            more (gen/elements [{} {} {:kind "flake" :area "wf" :count 3} {:sightings 2}])]
    (cond-> (merge {:at "2026-12-20T10:00:00Z" :from "W7" :text text} more) thread (assoc :thread thread))))

(def ^:private gen-triage
  "A run of steps over vents 1 to 7, of which some may not exist. Each case
  draws its own weights, so some mostly close and some mostly promote."
  (let [n (gen/choose 1 7)
        note (gen/elements [nil "" "not ours" "  spaced  "])
        close (gen/let [i n status (gen/elements ["wontfix" "wontfix" "addressed" "duplicate" "open" "gone" nil])
                        by (gen/elements [nil "" "skill obs"]) of (gen/one-of [(gen/return nil) (gen/fmap #(str "v" %) n)]) note note]
                [[:close i {:status status :by by :of of :note note}]])
        steps [(gen/fmap (fn [v] [[:report v]]) gen-vent)
               close
               (gen/fmap (fn [i] [[:close i {:status "wontfix"}] [:promote i] [:close i {:status "open" :note "again"}]]) n)
               (gen/fmap (fn [i] [[:promote i]]) n)
               (gen/let [i n to (gen/elements ["dismiss" "defer"])] [[:promote i] [:triage i to] [:promote i]])
               (gen/let [i n worked (gen/elements [[] [[:worker]]])] (into worked [[:promote i] [:triage i "accept"] [:promote i]]))
               (gen/fmap (fn [i] [[:foreign i]]) n)
               (gen/fmap (fn [k] [[:limit k]]) (gen/choose 0 4))]]
    (gen/let [start (gen/vector gen-vent 0 5)
              early (gen/elements [[] [] [[:promote 1] [:triage 1 "accept"]]])
              weights (gen/vector (gen/choose 1 8) (count steps))
              size (gen/frequency [[3 (gen/choose 1 6)] [2 (gen/choose 7 20)]])
              runs (gen/vector (gen/frequency (mapv vector weights steps)) size)]
      (into (into (mapv (fn [v] [:report v]) start) early) cat runs))))

(defn- triage-step
  [{:keys [vents clock next-followup] :as state} [op a b]]
  (let [i (when (number? a) (dec a))
        v (when i (get vents i))
        blank? #(str/blank? (str %))]
    (case op
      :report [(update state :vents conj {:line a :status "open"}) nil]
      :limit [state nil]
      :worker [(assoc state :worked? true) nil]
      :foreign [state 403]
      :close (let [{:keys [status by of note]} b
                   ok? (and v (case status
                                ("wontfix" "open") true
                                "addressed" (not (blank? by))
                                "duplicate" (and of (not= of (str "v" a)) (<= (parse-long (subs of 1)) (count vents)))
                                false))]
               (if ok?
                 [(-> (assoc state :clock (inc clock))
                      (assoc-in [:vents i] (cond-> {:line (:line v) :status status :closed clock :followup (:followup v)}
                                             (not (blank? note)) (assoc :note (str/trim note))
                                             (not (blank? by)) (assoc :by by)
                                             (= "duplicate" status) (assoc :of of))))
                  200]
                 [state 400]))
      :promote (cond (nil? v) [state 404]
                     (not= "open" (:status v)) [state 409]
                     (#{"proposed" "deferred"} (:state (:followup v))) [state 202]
                     :else [(-> (update state :next-followup inc)
                                (assoc-in [:vents i :followup] {:id (str "f" next-followup) :state "proposed"}))
                            202])
      :triage (if (#{"proposed" "deferred"} (:state (:followup v)))
                [(assoc-in state [:vents i :followup :state] ({"dismiss" "dismissed" "defer" "deferred" "accept" "accepted"} b)) 202]
                [state nil]))))

(defn- listed
  [vents status]
  (let [vs (map-indexed (fn [i v] (assoc v :id (str "v" (inc i)) :i i)) vents)
        open (sort-by (comp - :i) (filter #(= "open" (:status %)) vs))
        closed (sort-by (comp - :closed) (remove #(= "open" (:status %)) vs))]
    (for [{:keys [line id] :as v} (if (= "all" status) (concat open closed) open)]
      (merge line {:id id} (into {} (filter val) (select-keys v [:status :note :by :of :followup]))))))

(defn- triage-reached
  [model [op a b] model' want]
  (let [before (when (number? a) (get-in model [:vents (dec a)]))
        open? (= "open" (:status before))
        closes (and (= :close op) (= 200 want))
        promoted (when (and (= :promote op) (= 202 want)) (get-in model' [:vents (dec a) :followup]))
        accepted (and (= :triage op) (= "accept" b) (= 202 want))]
    (set (for [[label hit]
               {:closed (and closes (not= "open" (:status b)))
                :reopened (and closes (= "open" (:status b)) (not open?))
                :close-refused (and (= :close op) (= 400 want) before)
                :closed-vent-not-promoted (= 409 want)
                :promoted-again-is-the-same (and promoted (= (:id promoted) (get-in before [:followup :id])))
                :promoted-anew-after-a-dismissal (and promoted (= "dismissed" (get-in before [:followup :state])))
                :promoted-anew-after-an-accept (and promoted (= "accepted" (get-in before [:followup :state])))
                :accepted-where-its-thread-worked (and accepted (:worked? model) (:thread (:line before)))
                :accepted-from-a-thread-without-a-worker (and accepted (not (:worked? model)) (:thread (:line before)))
                :accepted-without-a-thread (and accepted (nil? (:thread (:line before))))
                :promoted-without-a-thread (and promoted (nil? (:thread (:line before))))
                :foreign-refused-on-an-open-vent (and (= :foreign op) open?)
                :limit-cuts (and (= :limit op) (< a (count (filter #(= "open" (:status %)) (:vents model')))))}
               :when hit]
           label))))

(defn- triage-problems
  [steps]
  (let [[harness elsewhere] (repeatedly 2 #(str (fs/create-temp-dir {:prefix "varv-web-repo"})))
        c (start-super :policy {:workers 1 :projects {"varv" {:repo harness :check "true"}}})
        dir (:dir c)
        s (assoc (site) :app (web/handler (:conversations c) (constantly "owner@example.com") dir))
        send! (fn [[op a b] model]
                (case op
                  :worker (when-not (:worked? model)
                            (varv.super.client/call! dir {:command :start-worker! :args {:thread "T1" :workflow :investigation :brief "look" :repo elsewhere}})
                            nil)
                  :report (do (spit (vents/log-file dir) (str (json/generate-string a) "\n") :append true) nil)
                  :limit nil
                  :foreign (post-super s (str "/api/vents/v" a (if (odd? a) "/close" "/followup")) {:status "wontfix"} {})
                  :close (post-super s (str "/api/vents/v" a "/close") b from-page)
                  :promote (post-super s (str "/api/vents/v" a "/followup") {} from-page)
                  :triage (when-let [f (get-in model [:vents (dec a) :followup])]
                            (when (#{"proposed" "deferred"} (:state f))
                              (post-super s (str "/api/super/followups/" (:id f) "/" b)
                                          {:id (str (random-uuid)) :until "2999-01-01"} from-page)))))
        look (fn [query] (let [[status body] (get-json s "/api/vents" query)]
                           [status (:open body) (mapv #(dissoc % :closed-at) (:vents body))]))]
    (try
      (varv.super.client/call! dir {:command :thread! :args {:title "where vents come from"}})
      (loop [model {:vents [] :clock 0 :next-followup 1} [step & more] steps]
        (if-not step
          []
          (let [[{:keys [vents] :as model'} want] (triage-step model step)
                [status body] (send! step model)
                [op a b] step
                before (when (number? a) (get-in model [:vents (dec a)]))
                followup (when (and (= :promote op) (= 202 want)) (get-in vents [(dec a) :followup]))
                n (count (filter #(= "open" (:status %)) vents))
                started (when (= [:triage "accept" 202] [op b status])
                          (:repo (:ok (varv.super.client/call! dir {:command :worker :args {:id (:id body)}}))))
                filed (when followup
                        (some #(when (= (:id followup) (:id %)) %) (:ok (varv.super.client/call! dir {:command :followups}))))
                problems
                (cond-> []
                  (not= want status) (conj [:answer step :want want :got status body])
                  (and (= [:triage "accept" 202] [op b want])
                       (not= started (if (and (:worked? model) (:thread (:line before))) elsewhere harness))) (conj [:started-in step started])
                  (and followup (not= (:id followup) (:followup body))) (conj [:followup step :want followup :got body])
                  (and followup (not (some #{(str "v" a)} (vents/unsettled dir "W99" (:brief filed))))) (conj [:brief-does-not-bind step filed])
                  (and followup (:thread (:line before)) (not= "T1" (:thread filed))) (conj [:filed-elsewhere step filed]))
                problems
                (into problems
                      (for [[query want] [[nil (listed vents "open")] ["status=all" (listed vents "all")]
                                          [(str "limit=" (if (= :limit op) a 0)) (take (if (= :limit op) a 0) (listed vents "open"))]]
                            :let [got (look query)]
                            :when (not= [200 n (vec want)] got)]
                        [:list step query :want [200 n (vec want)] :got got]))]
            (run! props/reached! (triage-reached model step model' want))
            (if (seq problems) problems (recur model' more)))))
      (finally (varv.super/stop! c)))))

(deftest property-vents-are-triaged-from-the-page
  (props/check "triage vents over http" 60
               (prop/for-all [steps gen-triage] (empty? (triage-problems steps)))
               :fast 40
               :explain triage-problems
               :reach #{:closed :reopened :close-refused :closed-vent-not-promoted :promoted-again-is-the-same
                        :promoted-anew-after-a-dismissal :promoted-anew-after-an-accept :promoted-without-a-thread
                        :accepted-where-its-thread-worked :accepted-from-a-thread-without-a-worker :accepted-without-a-thread :foreign-refused-on-an-open-vent :limit-cuts}))

(deftest property-a-bad-vents-request-is-refused
  (let [c (start-super)
        s (assoc (site) :app (web/handler (:conversations c) (constantly "owner@example.com") (:dir c)))]
    (try
      (spit (vents/log-file (:dir c)) (str (json/generate-string {:at "2026-12-20T10:00:00Z" :from "W7" :text "slot held"}) "\n"))
      (props/check "bad vents requests" 100
                   (prop/for-all [[query uri method body want]
                                  (gen/one-of
                                   [(gen/fmap (fn [q] [q "/api/vents" :get nil 400])
                                              (gen/elements ["status=closed" "limit=-1" "limit=ten" "limit=1.5" "limit=9999999999"]))
                                    (gen/fmap (fn [b] [nil "/api/vents/v1/close" :post b 400])
                                              (gen/elements [[] 7 nil {} {:status 7} {:status "wontfix" :note {:a 1}} {:status "duplicate" :of "v1"}]))
                                    (gen/fmap (fn [n] [nil "/api/vents/v1/close" :post {:status "wontfix" :note (apply str (repeat n "n"))} 413])
                                              (gen/elements [100001 100002]))
                                    (gen/fmap (fn [u] [nil u :post {} 404])
                                              (gen/elements ["/api/vents/x1/close" "/api/vents/v1" "/api/vents/v1/drop" "/api/vents/v1/close/x"]))
                                    (gen/fmap (fn [u] [nil u :get nil 405]) (gen/elements ["/api/vents/v1/close" "/api/vents/v1/followup"]))])]
                     (let [before (vents/all (:dir c))]
                       (and (= want (first (if (= :get method) (get-json s uri query) (post-super s uri body from-page))))
                            (= before (vents/all (:dir c)))))))
      (finally (varv.super/stop! c)))
    (is (= 503 (first (get-json s "/api/vents"))) "with the controller stopped")))

(deftest compact-inbox-paginates-caches-etag-and-invalidates-on-commit
  (let [c (start-super)
        dir (:dir c)
        s (assoc (site) :app (web/handler (:conversations c) (constantly "owner@example.com") dir))]
    (try
      (dotimes [i 8]
        (let [id (:ok (varv.super.client/call! dir {:command :thread! :args {:title (str "Thread " i)}}))]
          (varv.super.client/call! dir {:command :read! :args {:threads [id] :read true}})
          (when (< i 3)
            (varv.super.client/call! dir {:command :archive! :args {:thread id}}))))
      (let [r1 ((:app s) {:uri "/api/super/threads" :request-method :get
                          :headers (assoc owner-headers "accept-encoding" "gzip")
                          :query-string "compact=1&limit=2&archived=0"})
            etag (get-in r1 [:headers "ETag"])
            r304 ((:app s) {:uri "/api/super/threads" :request-method :get
                            :headers (assoc owner-headers "if-none-match" etag)
                            :query-string "compact=1&limit=2&archived=0"})
            [status body] (get-json s "/api/super/threads" "compact=1&limit=2&archived=0")
            by-sec (into {} (map (juxt :section identity)) (:sections body))]
        (is (= 200 (:status r1)))
        (is (string? etag))
        (is (= 304 (:status r304)) "cached compact inbox answers 304 on matching ETag")
        (is (= 200 status))
        (is (number? (:rev body)))
        (is (= 0 (:vents-open body)))
        (is (not (contains? body :order)) "compact omits unused :order")
        (is (= 2 (count (get-in by-sec ["quiet" :threads]))) "quiet is capped at limit")
        (is (= 5 (get-in by-sec ["quiet" :total])))
        (is (true? (get-in by-sec ["quiet" :more])))
        (is (= 0 (count (get-in by-sec ["archived" :threads]))) "archived=0 sends no archived rows")
        (is (= 3 (get-in by-sec ["archived" :total])))
        (is (true? (get-in by-sec ["archived" :more])))
        (let [[q-status q-body] (get-json s "/api/super/threads" "compact=1&limit=2&archived=0&queue=1")]
          (is (= 200 q-status))
          (is (map? (:queue q-body)) "queue=1 embeds canonical queue snapshot in the single threads response")
          (is (contains? (:queue q-body) :counts)))
        (varv.super.client/call! dir {:command :thread! :args {:title "Fresh thread"}})
        (let [r2 ((:app s) {:uri "/api/super/threads" :request-method :get
                            :headers (assoc owner-headers "if-none-match" etag)
                            :query-string "compact=1&limit=2&archived=0"})
              [_ body2] (get-json s "/api/super/threads" "compact=1&limit=2&archived=0")]
          (is (= 200 (:status r2)) "commit invalidates cached ETag")
          (is (> (:rev body2) (:rev body)))))
      (finally (varv.super/stop! c)))))

(deftest push-stream-sends-initial-inbox-synced-and-compact-delta-patches
  (let [c (start-super)
        port (+ 20000 (rand-int 20000))
        {:keys [stop]} (web/serve! {:conversations (:conversations c) :super-dir (:dir c) :port port
                                    :owner (constantly "owner@example.com")})
        open-sse (fn [qs]
                   (let [sock (doto (java.net.Socket. "127.0.0.1" (int port)) (.setSoTimeout 5000))
                         out (.getOutputStream sock)]
                     (.write out (.getBytes (str "GET /api/super/stream?" qs " HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                                                 "tailscale-user-login: owner@example.com\r\n\r\n")))
                     (.flush out)
                     (let [r (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream sock)))]
                       (dorun (take-while seq (repeatedly #(.readLine r))))
                       {:sock sock :reader r})))
        next-event (fn [^java.io.BufferedReader r]
                     (loop [ev nil data nil]
                       (let [line (.readLine r)]
                         (cond (nil? line) {:event ev :data data}
                               (re-matches #"[0-9a-f]+" line) (recur ev data)
                               (str/blank? line) (if (or ev data) {:event ev :data data} (recur nil nil))
                               (str/starts-with? line "event: ") (recur (subs line 7) data)
                               (str/starts-with? line "data: ") (recur ev (subs line 6))
                               :else (recur ev data)))))]
    (try
      (varv.super.client/call! (:dir c) {:command :thread! :args {:title "Initial thread"}})
      (let [{:keys [sock reader]} (open-sse "push=1&limit=10&archived=0&thread=T1")]
        (try
          (let [e1 (next-event reader)
                inbox (json/parse-string (:data e1) true)
                e2 (next-event reader)
                t1 (json/parse-string (:data e2) true)]
            (is (= "inbox" (:event e1)) "push stream immediately sends initial inbox")
            (is (number? (:rev inbox)))
            (is (map? (:queue inbox)) "push stream initial inbox includes :queue")
            (is (= "thread" (:event e2)) "open thread detail is pushed immediately on connect")
            (is (= "T1" (:id t1)))
            (let [{sock2 :sock r2 :reader} (open-sse (str "push=1&limit=10&archived=0&rev=" (:rev inbox)))]
              (try
                (let [s1 (next-event r2)]
                  (is (= "synced" (:event s1)))
                  (is (= (:rev inbox) (:rev (json/parse-string (:data s1) true)))))
                (finally (.close ^java.net.Socket sock2))))
            (varv.super.client/call! (:dir c) {:command :thread! :args {:title "Second thread"}})
            (let [p1 (next-event reader)
                  patch (json/parse-string (:data p1) true)]
              (is (= "patch" (:event p1)))
              (is (= (:rev inbox) (:base-rev patch)))
              (is (> (:rev patch) (:rev inbox)))
              (is (= #{:T2} (set (keys (:upsert patch)))) "patch upserts only the changed thread")))
          (finally (.close ^java.net.Socket sock))))
      (finally (stop) (varv.super/stop! c)))))

(deftest inbox-patch-reconstructs-next-inbox-or-returns-noop
  (let [row1 {:id "T1" :title "One" :status "working"}
        row2 {:id "T2" :title "Two" :status "quiet"}
        prev {:rev 1 :badge 0 :vents-open 0 :router nil :needs-you [] :backlog []
              :sections [{:section :working :title "Working" :threads [row1]}
                         {:section :quiet :title "Quiet" :threads [row2]}]}]
    (is (= :noop (web/inbox-patch prev (assoc prev :rev 2))))
    (let [row2' (assoc row2 :title "Two updated")
          curr (assoc prev :rev 2 :sections [{:section :working :title "Working" :threads [row1]}
                                             {:section :quiet :title "Quiet" :threads [row2']}])
          p (web/inbox-patch prev curr)]
      (is (= 1 (:base-rev p)))
      (is (= 2 (:rev p)))
      (is (= {"T2" row2'} (:upsert p))))))

(deftest biogate-api-proxies-pending-and-deny-with-origin-check
  (let [pending (atom {:id 42 :action "root_reboot" :risk "high" :summary "reboot laptop"
                       :trust_phrase "amber cedar" :rp_id "asahi-guix.tailbf68ad.ts.net"})
        denied (atom nil)
        port (+ 20000 (rand-int 20000))
        stop (org.httpkit.server/run-server
              (fn [{:keys [uri request-method]}]
                (cond
                  (and (= :get request-method) (= "/api/pending" uri))
                  (if-let [p @pending]
                    {:status 200 :headers {"content-type" "application/json"} :body (json/generate-string p)}
                    {:status 404 :headers {"content-type" "application/json"} :body "{\"error\":\"no_pending\"}"})
                  (and (= :post request-method) (re-matches #"/api/deny/\d+" uri))
                  (do (reset! denied (last (str/split uri #"/")))
                      (reset! pending nil)
                      {:status 200 :headers {"content-type" "application/json"} :body "{\"ok\":true}"})
                  :else {:status 404 :body "not found"}))
              {:ip "127.0.0.1" :port port})
        s (site)]
    (try
      (binding [web/*biogate-url* (str "http://127.0.0.1:" port)]
        (let [[st body] (get-json s "/api/biogate/pending")]
          (is (= 200 st))
          (is (= 42 (get-in body [:pending :id])))
          (is (= "https://asahi-guix.tailbf68ad.ts.net:8446/approve/42" (get-in body [:pending :approve-url]))))
        (is (= 403 (first (post-super s "/api/biogate/deny/42" {} {}))) "cross-origin deny refused")
        (is (= 404 (first (post-super s "/api/biogate/deny/not-a-num" {} from-page))))
        (is (= [200 {:ok true :id "42"}] (post-super s "/api/biogate/deny/42" {} from-page)))
        (is (= "42" @denied))
        (is (= [200 {:pending nil}] (get-json s "/api/biogate/pending"))))
      (finally (stop)))))

(deftest pwa-manifest-icon-and-doc-reader-bridge-are-served
  (let [s (docs-site)
        {:keys [status headers body]} ((:app s) {:uri "/manifest.webmanifest" :request-method :get :headers owner-headers})
        icon ((:app s) {:uri "/icon.svg" :request-method :get :headers owner-headers})
        doc-path ((:page s) "docs/guide.html" (str "<!doctype html><html><body><h2>Intro</h2></body></html>" tag))
        doc (view s doc-path)]
    (is (= 200 status))
    (is (= "application/manifest+json" (headers "Content-Type")))
    (is (str/includes? (headers "Content-Security-Policy") "manifest-src 'self'"))
    (is (= "standalone" (:display (json/parse-string (slurp body) true))))
    (is (= 200 (:status icon)))
    (is (= "image/svg+xml" ((:headers icon) "Content-Type")))
    (is (= 200 (:status doc)))
    (let [body (slurp (:body doc))]
      (is (str/includes? body "varv-doc-headings"))
      (is (str/includes? body "window.varv="))
      (is (str/includes? body "varv-doc-state-set"))
      (is (str/includes? body "varv-doc-send"))
      (is (str/includes? body "varv-doc-download")))))

(deftest dual-way-doc-state-roundtrip-optimistic-lock-and-1mib-cap
  (let [{:keys [page app]} (docs-site)
        state-dir (str (fs/create-temp-dir {:prefix "varv-doc-state"}))
        doc-path (page "docs/widget.html"
                       (explainer/page {:title "Picker" :description "Interactive picker" :thread "T42"
                                        :kind :widget :status :living :body "<p>Pick</p>"}))
        enc (java.net.URLEncoder/encode doc-path "UTF-8")
        put-state (fn [body headers]
                    (let [r (app {:uri "/api/docs/state"
                                  :query-string (str "path=" enc)
                                  :request-method :put
                                  :headers (merge owner-headers headers)
                                  :body (java.io.ByteArrayInputStream. (.getBytes (json/generate-string body) "UTF-8"))})]
                      [(:status r) (json/parse-string (:body r) true)]))
        get-state (fn [path-str]
                    (let [r (app {:uri "/api/docs/state"
                                  :query-string (str "path=" (java.net.URLEncoder/encode path-str "UTF-8"))
                                  :request-method :get
                                  :headers owner-headers})]
                      [(:status r) (json/parse-string (:body r) true)]))]
    (binding [web/*doc-state-dir* state-dir]
      (let [[st body] (get-state doc-path)]
        (is (= 200 st))
        (is (= 0 (:version body)))
        (is (nil? (:state body))))
      (is (= 404 (first (get-state "/etc/passwd"))) "unlisted doc state is 404")
      (is (= 403 (first (put-state {:state {:a 1}} {}))) "cross-origin PUT refused")
      (let [[st body] (put-state {:state {:pick "B" :notes ["fast"]}} from-page)]
        (is (= 200 st))
        (is (= 1 (:version body)))
        (is (= {:pick "B" :notes ["fast"]} (:state body))))
      (is (= {:pick "B" :notes ["fast"]} (:state (docs/read-state state-dir doc-path)))
          "agent-side docs/read-state sees the same persisted state")
      (docs/write-state! state-dir doc-path {:pick "C"} {:expected-version 1})
      (let [[st body] (get-state doc-path)]
        (is (= 200 st))
        (is (= 2 (:version body)))
        (is (= {:pick "C"} (:state body))))
      (let [[st body] (put-state {:state {:pick "stale"} :expected-version 1} from-page)]
        (is (= 409 st) "stale expected-version returns 409 conflict")
        (is (= 2 (get-in body [:current :version]))))
      (let [big (apply str (repeat (+ docs/max-state-bytes 128) "x"))
            [st _] (put-state {:state {:blob big}} from-page)]
        (is (= 413 st) "payload over 1 MiB is rejected with 413")))))

(deftest dual-way-doc-send-validates-and-delivers-to-super
  (with-super
    (fn [_ {:keys [dir]} root]
      (let [base (str (fs/create-temp-dir {:prefix "varv-doc-send"}))
            doc-path (str (fs/path base "docs" "picker.html"))
            _ (do (fs/create-dirs (fs/parent doc-path))
                  (spit doc-path (explainer/page {:title "Picker" :description "Choose option"
                                                  :thread "T1" :kind :widget :body "<p>Hi</p>"})))
            real-doc (str (fs/real-path doc-path))
            app (web/handler (str (fs/create-temp-dir)) (constantly "owner@example.com") dir
                             (constantly [(str (fs/path base "docs"))]))
            post-send (fn [body headers]
                        (let [r (app {:uri "/api/docs/send"
                                      :request-method :post
                                      :headers (merge owner-headers headers)
                                      :body (java.io.ByteArrayInputStream. (.getBytes (json/generate-string body) "UTF-8"))})]
                          [(:status r) (json/parse-string (:body r) true)]))]
        (is (= 403 (first (post-send {:path real-doc :text "go"} {}))) "cross-origin send refused")
        (is (= 404 (first (post-send {:path "/tmp/not-listed.html" :text "go"} from-page))) "unlisted doc refused")
        (is (= 400 (first (post-send {:path real-doc :text "   "} from-page))) "empty action refused")
        (let [[st body] (post-send {:path real-doc :text "Approved option B" :action "pick" :data {:opt "B"} :target "super"} from-page)
              mailbox (fs/path root "mailbox")]
          (is (= 202 st) (pr-str body))
          (is (= "super" (:delivered-to body)))
          (wait-for #(seq (fs/glob mailbox "*.json")))
          (let [delivered (slurp (str (first (fs/glob mailbox "*.json"))))]
            (is (str/includes? delivered "Approved option B"))
            (is (str/includes? delivered "action=pick"))))))))
