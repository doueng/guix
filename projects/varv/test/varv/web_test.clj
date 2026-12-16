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
            [clojure.test :refer [deftest is testing use-fixtures]]))

(use-fixtures :once hermetic/fixture)

(def ^:private app-cljs (str (fs/path (fs/parent (fs/parent (fs/parent *file*))) "src" "varv" "web" "app.cljs")))

(deftest the-page-counts-what-the-badge-counts
  ;; T265: the page's header said "1 need you" while its empty pane, from the
  ;; badge, said "Nothing needs you": app.cljs counted a stuck thread
  ;; (Needs attention) that the badge, Tern and Emacs do not.
  (let [src (slurp app-cljs)
        page (set (re-seq #"[a-z-]+" (second (re-find #"\(def needs-you #\{([^}]*)\}\)" src))))
        badge (set (map name @(requiring-resolve 'varv.super.model/needs-you-sections)))]
    (is (seq badge))
    (is (= badge page))))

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
  "A Router conversation under site S that rolled over once (T267): N1 messages
  in its first session, N2 in the one it continued in. Returns the newer dir."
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
        {:keys [status headers body]} (app {:uri "/" :request-method :get :headers owner-headers})]
    (is (= 200 status))
    (is (str/includes? (slurp body) "(ns app"))
    (is (str/includes? (headers "Content-Security-Policy") "default-src 'none'"))))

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
  (is (not (re-find #"\(\?<[=!]" (slurp (str (fs/path (fs/parent app-cljs) "markdown.cljc")))))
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
  "A site whose only doc root is <base>/docs, with a tagged page outside it."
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
    ;; A sparse 200 MB page, more than the capped heap below can hold whole.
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
  "A controller in a temporary directory whose launch makes plain directories
  and keeps the open! spec instead of opening Emacs."
  []
  (let [dir (str (fs/create-temp-dir {:prefix "varv-web-super"}))
        conversations (str (fs/create-temp-dir {:prefix "varv-web-super-conv"}))
        opened (atom nil)]
    (assoc (varv.super/start! {:dir dir :conversations conversations :scan-ms 10
                               :launch {:workspace! (fn [_ w] (str (fs/create-dirs (fs/path dir "ws" (:thread w)))))
                                        :open! (fn [spec] (reset! opened spec) "buf")
                                        :retire! (constantly nil) :release! (constantly nil)}})
           ::opened opened)))

(defn- run-worker
  "Start a Worker on T1 of controller C and take its brief, as its session
  would. Returns its token."
  [c]
  (varv.super.client/call! (:dir c) {:command :start-worker! :args {:thread "T1" :workflow :investigation :brief "look" :repo (str (fs/home))}})
  (let [mailbox (fs/path (:conversations c) "super-W1" "mailbox")]
    (wait-for #(seq (fs/glob mailbox "*.json")))
    (doseq [f (fs/glob mailbox "*.json")] (fs/delete f))
    (wait-for #(= :done (get-in @(:state c) [:outbox "o1" :state])))
    (:token @(::opened c))))

(defn- with-super
  "A site whose inbox is a controller in a temporary directory, with one thread,
  a Worker and an open ask. Calls F with the site, the controller and the
  Worker's conversation root."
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
  ;; T417: the list is fetched on every change and reconnect and kept on the phone.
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
        open (fn [login]
               (let [sock (doto (java.net.Socket. "127.0.0.1" (int port)) (.setSoTimeout 5000))
                     out (.getOutputStream sock)]
                 (.write out (.getBytes (str "GET /api/super/stream HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                                             "tailscale-user-login: " login "\r\n\r\n")))
                 (.flush out)
                 (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream sock)))))
        head (fn [lines] (vec (take-while seq (repeatedly #(.readLine lines)))))]
    (try
      (is (str/includes? (first (head (open "guest@example.com"))) "403") "only the owner may listen")
      (let [lines (open "owner@example.com")
            h (head lines)
            body-lines (fn [] (remove #(re-matches #"[0-9a-f]+" %) (repeatedly #(.readLine lines))))]
        (is (str/includes? (first h) "200"))
        (is (some #(re-find #"(?i)content-type: text/event-stream" %) h))
        (is (= "retry: 3000" (first (body-lines))))
        (varv.super.client/call! (:dir c) {:command :thread! :args {:title "heard"}})
        (is (= "event: changed" (first (remove str/blank? (body-lines)))) "a new thread reaches the page without a reload")
        (Thread/sleep 1000)
        (varv.transcript/append! (str (fs/path (:conversations c) web/router-id)) {:role "assistant" :content "said"})
        (is (= ["event: transcript" "data: router"]
               (take 2 (drop-while #(not= "event: transcript" %) (remove str/blank? (body-lines)))))
            "what the Router writes reaches the page without a poll"))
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
  ;; T444: a reboot is a request file for ~/guix's root helper; the page
  ;; tells the laptop is back by a new boot id.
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
      (is (= [200 {:boot-id "0b1e5f0a-1111" :booted-at 1765530000 :can-reboot false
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
      ;; 1-click dismiss without :reason works.
      (is (= 202 (first (post-super s "/api/super/followups/f3/dismiss" {:id "d-1"} from-page))))
      ;; Batch dismiss clears multiple low items at once.
      (is (= 202 (first (post-super s "/api/super/followups/batch/dismiss" {:id "d-batch" :ids ["f1" "f2"]} from-page))))
      (let [[_ body] (get-json s "/api/super/threads")]
        (is (empty? (:backlog body)))
        (is (empty? (filter #(= "followup" (:kind %)) (:needs-you body))))))))
