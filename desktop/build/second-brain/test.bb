#!/usr/bin/env snabb
(require '[babashka.fs :as fs]
         '[babashka.http-client :as http]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str]
         '[clojure.test :refer [deftest is run-tests]]
         '[clojure.test.check :as tc]
         '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop]
         '[org.httpkit.server :as server])
(def repo (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(load-file (str repo "/desktop/build/second-brain/builder.bb"))
(alias 'b 'second-brain-builder)

(deftest accepts-known-kinds
  (is (= {:file "/var/lib/second-brain/inbox/chrome.json"
          :args ["import-chrome" "/var/lib/second-brain/inbox/chrome.json"]}
         (b/parse-command "chrome")))
  (is (= ["import-html" "/var/lib/second-brain/inbox/bookmarks.html" "safari"]
         (:args (b/parse-command "html safari"))))
  (is (= ["import-x" "likes" "/var/lib/second-brain/inbox/like.js"]
         (:args (b/parse-command " x-likes "))))
  (is (= ["import-x" "export" "/var/lib/second-brain/inbox/x-export.json"]
         (:args (b/parse-command "x-export"))))
  (is (= ["import-x" "api" "/var/lib/second-brain/inbox/x-api.json"]
         (:args (b/parse-command "x-api"))))
  (is (= ["import-x" "linear" "/var/lib/second-brain/inbox/x-linear.txt"]
         (:args (b/parse-command "x-linear"))))
  (is (= ["import-github" "/var/lib/second-brain/inbox/github.json"]
         (:args (b/parse-command "github")))))

(deftest refuses-everything-else
  (doseq [c [nil "" "sh" "chrome extra" "html" "html ../../etc" "html Safari"
             "html safari more" "x-likes /etc/passwd" "x-api --full" "x-linear ../x" "rm -rf /" "chrome; id"]]
    (is (nil? (b/parse-command c)) (pr-str c))))

(deftest owner-from-status
  (is (= "me@example.com"
         (b/owner-login {"Self" {"UserID" 42}
                         "User" {"42" {"LoginName" "me@example.com"}
                                 "7" {"LoginName" "other@example.com"}}})))
  (is (nil? (b/owner-login {"Self" {}}))))

;; --- second-brain-push github, against stand-ins for gh and ssh on PATH

(def fake-gh "#!/bin/sh
for last; do :; done
case \"$last\" in
  user/starred*) cat \"$FAKE/stars.json\" ;;
  *) echo \"$last\" >> \"$FAKE/fetched\"
     f=\"$FAKE/$(echo \"$last\" | tr / _)\"
     if [ -f \"$f.err\" ]; then cat \"$f.err\" >&2; exit 1; else cat \"$f\"; fi ;;
esac
")

(def fake-ssh "#!/bin/sh
cat > \"$FAKE/pushed.json\"
exit \"$(cat \"$FAKE/ssh-exit\")\"
")

(defn script! [file text]
  (fs/create-dirs (fs/parent file))
  (spit (str file) text)
  (fs/set-posix-file-permissions file "rwx------"))

(def gen-steps
  (gen/vector
   (gen/hash-map :change (gen/elements [:nothing :stars :stars :description :push :readme-fails :readme-gone :day :day])
                 :repo (gen/choose 0 1)
                 :ssh (gen/frequency [[4 (gen/return 0)] [1 (gen/elements [1 255])]]))
   1 6))

(defn apply-change
  "The repos on GitHub after CHANGE to REPO. :text is the README, :error why there is none."
  [repos {:keys [change repo]}]
  (case change
    :stars (update-in repos [repo :stars] inc)
    :description (update-in repos [repo :description] str "!")
    :push (update repos repo #(-> % (update :pushed inc) (assoc :text (str "text " (:pushed %)) :error nil)))
    :readme-fails (update repos repo #(-> % (update :pushed inc) (assoc :error "gh: HTTP 502")))
    :readme-gone (update repos repo #(-> % (update :pushed inc) (assoc :error "gh: Not Found (HTTP 404)")))
    repos))

(defn run-push! [dir repos exit n]
  (let [readme #(str dir "/repos_o_r" % "_readme")]
    (doseq [f ["/pushed.json" "/fetched"]] (fs/delete-if-exists (str dir f)))
    (spit (str dir "/ssh-exit") exit)
    (doseq [[i {:keys [text error]}] (map-indexed vector repos)]
      (spit (readme i) text)
      (if error (spit (str (readme i) ".err") error) (fs/delete-if-exists (str (readme i) ".err"))))
    (spit (str dir "/stars.json")
          (json/generate-string
           (map-indexed (fn [i {:keys [stars description pushed]}]
                          {:starred_at "2026-01-01T00:00:00Z"
                           :repo {:id i :full_name (str "o/r" i) :html_url (str "https://github.com/o/r" i)
                                  :description description :stargazers_count stars :pushed_at (str pushed)
                                  :updated_at (str "noise " n)}})
                        repos)))
    (let [r (p/sh {:extra-env {"FAKE" dir "HOME" dir "XDG_RUNTIME_DIR" dir
                               "PATH" (str dir "/bin:" (System/getenv "PATH"))}}
                  "snabb" (str "-Duser.home=" dir) (str repo "/desktop/bin/second-brain-push") "github")
          lines #(if (fs/exists? (str dir %)) (str/split-lines (slurp (str dir %))) [])]
      {:exit (:exit r) :err (:err r) :fetched (count (lines "/fetched"))
       :pushed (when (fs/exists? (str dir "/pushed.json")) (json/parse-string (slurp (str dir "/pushed.json")) true))})))

(defn cached
  "The model of the README cache after a run: only a repo pushed since is fetched."
  [cache repos]
  (mapv (fn [{:keys [pushed] :as old} repo]
          (cond (= pushed (:pushed repo)) old
                (nil? (:error repo)) (select-keys repo [:pushed :text])
                (str/includes? (:error repo) "404") {:pushed (:pushed repo) :text nil}
                :else old))
        cache repos))

(defn pushes-follow-model? [seen steps]
  (fs/with-temp-dir [tmp {}]
    (let [dir (str tmp)
          stamp (str dir "/.local/state/second-brain-push/github.json")
          fresh {:stars 0 :description "d" :pushed 0 :text "text" :error nil}]
      (script! (fs/path dir "bin/gh") fake-gh)
      (script! (fs/path dir "bin/ssh") fake-ssh)
      (loop [repos [fresh fresh] cache [nil nil] last-push nil n 0 [{:keys [change ssh] :as step} & more] steps]
        (if (nil? step)
          true
          (let [repos (apply-change repos step)
                _ (when (and (= :day change) last-push)
                    (spit stamp (json/generate-string (update (json/parse-string (slurp stamp)) "at" - 86400))))
                last-push (cond-> last-push (and last-push (= :day change)) (assoc :old? true))
                stale (count (filter true? (map #(not= (:pushed %1) (:pushed %2)) cache repos)))
                cache (cached cache repos)
                stable (mapv (fn [repo c] [(:description repo) (:text c)]) repos cache)
                full [stable (mapv (juxt :stars :pushed) repos)]
                push? (and (not= full (:full last-push))
                           (or (not= stable (:stable last-push)) (:old? last-push)))
                r (run-push! dir repos ssh n)
                sent (mapv (fn [{:keys [repo readme]}] [(:description repo) readme]) (:pushed r))]
            (swap! seen conj change (cond (not push?) :skipped (:old? last-push) :daily :else :sent))
            (if (and (= (if (and push? (= 1 ssh)) 1 0) (:exit r))
                     (= stale (:fetched r))
                     (= (if push? stable []) sent))
              (recur repos cache (if (and push? (= 0 ssh)) {:full full :stable stable} last-push) (inc n) more)
              (do (println "step" n step "gave" r) false))))))))

(deftest github-pushes-only-what-changed
  (let [seen (atom #{})
        seed (some-> (System/getenv "BRAIN_PROP_SEED") parse-long)
        r (tc/quick-check 30 (prop/for-all [steps gen-steps] (pushes-follow-model? seen steps))
                          :seed (or seed (System/nanoTime)))]
    (is (:pass? r) (pr-str (:seed r) (get-in r [:shrunk :smallest])))
    (when-not seed
      (is (every? @seen [:nothing :stars :description :push :readme-fails :readme-gone :day :skipped :daily :sent])
          (str "reached only " @seen ", BRAIN_PROP_SEED=" (:seed r))))))

;; --- desktop/bin/brain against the real server, with a stand-in for tailscale serve

(defn free-port [] (with-open [s (java.net.ServerSocket. 0)] (.getLocalPort s)))

(defn login-proxy
  "Like tailscale serve: forwards each request to PORT and names the caller."
  [port]
  (fn [{:keys [uri query-string]}]
    (let [r (http/get (str "http://127.0.0.1:" port uri (when query-string (str "?" query-string)))
                      {:headers {"Tailscale-User-Login" "me@example.com"} :throw false})]
      {:status (:status r) :headers {"Content-Type" (get-in r [:headers "content-type"])} :body (:body r)})))

(defn brain [port & args]
  (let [r (apply p/sh {:extra-env {"BRAIN_URL" (str "http://127.0.0.1:" port)}}
                 (str repo "/desktop/bin/brain") args)]
    (assoc r :json #(json/parse-string (:out r) true))))

(deftest cli-reads-the-real-server
  (fs/with-temp-dir [tmp {}]
    (let [project (str repo "/projects/second-brain")
          opts {:dir project :extra-env {"BRAIN_DB" (str tmp "/data/brain.db") "BRAIN_OWNER" "me@example.com"}}
          stars (str tmp "/stars.json")
          port (free-port)]
      (spit stars (json/generate-string
                   (for [[n readme] [["alpha" "zettelkasten \u001b[31mred\u001b[0m"] ["beta" nil]]]
                     {:starred_at "2026-01-01T12:00:00Z" :readme readme
                      :repo {:full_name (str "o/" n) :html_url (str "https://github.com/o/" n)
                             :description (str n " notes") :topics ["Notes"] :language "C++"}})))
      (is (zero? (:exit (p/sh opts "snabb" "import-github" stars))))
      (let [serve (p/process (merge opts {:out :pipe :err :inherit}) "snabb" "serve" "--port" (str port))
            stop (server/run-server (login-proxy port) {:ip "127.0.0.1" :port 0})
            proxy (:local-port (meta stop))]
        (try
          ;; The server prints one line once it listens.
          (.readLine (java.io.BufferedReader. (java.io.InputStreamReader. (:out serve))))
          (is (= [1 ""] ((juxt :exit :out) (brain port "topics"))) "without the login header")
          (is (= ["o/alpha: alpha notes"]
                 (map :title (:items ((:json (brain proxy "search" "zettel" "--tag" "c++" "--source" "github-star" "--json")))))))
          (is (= [1 true] ((juxt (comp count :items) :more) ((:json (brain proxy "recent" "--limit" "1" "--json"))))))
          (is (= "2  c++\n2  notes\n" (:out (brain proxy "topics"))))
          (is (= "o/alpha" (get-in ((:json (brain proxy "show" "1" "--json"))) [:meta :full_name])))
          (let [out (:out (brain proxy "show" "1"))]
            (is (str/includes? out "zettelkasten"))
            (is (not (str/includes? out "\u001b")) "a saved page cannot drive the terminal"))
          (is (= 1 (:exit (brain proxy "show" "99"))))
          (is (= "Nothing found.\n" (:out (brain proxy "search" "absent"))))
          (doseq [args [[] ["search"] ["show" "x"] ["recent" "--limit"] ["recent" "--limit" "0"]
                        ["topics" "--tag" "a"] ["search" "a" "--nope"] ["drop"]]]
            (is (= 2 (:exit (apply brain proxy args))) (pr-str args)))
          (finally (stop) (p/destroy-tree serve)))))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
