(ns brain.radar-test
  (:require [babashka.fs :as fs]
            [brain.db :as db]
            [brain.db-test :refer [with-db]]
            [brain.export :as export]
            [brain.props :as props]
            [brain.radar :as radar]
            [brain.summarize :as summarize]
            [brain.web :as web]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(defn- request [method uri query headers body]
  (web/handler {:request-method method :uri uri :query-string query :headers headers
                :body (when body (java.io.ByteArrayInputStream. (.getBytes body "UTF-8")))}))

(defn- get-json [uri query]
  (json/parse-string (:body (request :get uri query {"host" "brain.tail1.ts.net"} nil)) true))

(defn- save [i m]
  (merge {:norm-url (str "https://e.com/" i) :url (str "https://e.com/" i) :title (str "Item " i) :site "e.com"
          :kind "page" :source "chrome" :saved-at i :tags []}
         m))

(defn- with-file
  "Call F with the path of a file holding VALUE as JSON, as the builder hands imports over."
  [value f]
  (fs/with-temp-dir [dir {}]
    (let [path (str (fs/path dir "in.json"))]
      (spit path (json/generate-string value))
      (f path))))

;; --- the life of a proposal

;; The first two are one idea typed twice; the two long ones differ only at the end.
(def long-title (str "Move " (str/join " " (repeat 14 "every")) " timer to"))
(def titles [[:a "Use C++ modules!"] [:a "use c modules"] [:b "H\u00e4mta <b>loggar</b>"]
             [:c (str long-title " one")] [:d (str long-title " two")]])

(def gen-ids (gen/vector (gen/elements [1 2 3]) 1 3))

(def commands
  {:propose (gen/let [[idea title] (gen/elements titles) kind (gen/elements ["improvement" "project"])
                      why (gen/elements ["Because it's faster." "Less to run."]) ids gen-ids
                      flaw (gen/frequency [[5 (gen/return nil)]
                                           [2 (gen/elements [{:kind "idea"} {:title " "} {:rationale nil} {:source_item_ids []}
                                                             {:source_item_ids [1 99]} {:source_item_ids ["1"]}
                                                             {:source_item_ids 1} {:title "?!"}])]])]
              [:propose idea (merge {:title title :kind kind :rationale why :source_item_ids ids :target_project "kaj"} flaw) (some? flaw)])
   :press (gen/let [id (gen/frequency [[8 (gen/choose 1 3)] [1 (gen/elements [0 99])]])
                    to (gen/frequency [[8 (gen/elements ["saved" "dismissed" "new"])] [1 (gen/elements ["promoted" "" "x' OR 1=1"])]])
                    from (gen/frequency [[6 (gen/elements [nil "https://b.tail1.ts.net:8443"])]
                                         [1 (gen/elements ["https://evil.test" "null"])]])]
            [:press id to from])
   :promote (gen/let [id (gen/frequency [[8 (gen/choose 1 3)] [1 (gen/return 99)]])
                      thread (gen/elements ["T1" "T42" "42; rm"])]
              [:promote id thread])})

(def decided-then-proposed-again
  "The opening a random mix seldom makes: two long ideas, one of them dismissed and then proposed again."
  (let [propose (fn [[idea title]] [:propose idea {:title title :kind "project" :rationale "Less to run." :source_item_ids [1]
                                                   :target_project "kaj"} false])
        [c d] (drop 3 titles)]
    [(propose c) (propose d) [:press 1 "dismissed" nil] (propose c)]))

(def gen-commands
  (gen/let [opening (gen/frequency [[2 (gen/return [])] [1 (gen/return decided-then-proposed-again)]])
            active (gen/not-empty (gen/set (gen/elements [:propose :press :promote])))
            weights (gen/vector (gen/choose 1 6) 3)
            start (gen/vector (:propose commands) 0 3)
            n (gen/frequency [[3 (gen/choose 0 5)] [1 (gen/choose 6 20)]])
            more (gen/vector (gen/frequency (mapv (fn [w k] [w (commands k)]) weights (sort active))) n)]
    (-> opening (into start) (into more))))

(defn- step
  "The proposals after COMMAND: a vector in order of id."
  [ideas [op a b c]]
  (let [there? (and (pos-int? a) (<= a (count ideas)))]
    (case op
      :propose (if c
                 ideas
                 (let [fresh {:idea a :title (:title b) :kind (:kind b) :rationale (:rationale b)
                              :ids (distinct (:source_item_ids b))}
                       at (first (keep-indexed #(when (= a (:idea %2)) %1) ideas))]
                   (if at (update ideas at merge fresh) (conj ideas (assoc fresh :status "new" :thread nil)))))
      :press (if (and there? (#{"saved" "dismissed" "new"} b) (not (#{"https://evil.test" "null"} c)))
               (assoc-in ideas [(dec a) :status] b)
               ideas)
      :promote (if (and there? (not= "42; rm" b)) (update ideas (dec a) assoc :status "promoted" :thread b) ideas))))

(defn- run-command! [[op a b c]]
  (case op
    :propose (with-file [b] radar/import!)
    :press (request :post (str "/ideas/" a "/status") nil (cond-> {"host" "b.tail1.ts.net:8443"} c (assoc "origin" c))
                    (str "view=all&status=" (web/enc b)))
    :promote (try (with-file [{:id a :status "promoted" :varv_thread b}] radar/import-status!)
                  (catch clojure.lang.ExceptionInfo _ nil))))

(defn- shown [ideas statuses]
  (set (keep-indexed (fn [i idea] (when (statuses (:status idea)) (assoc idea :id (inc i)))) ideas)))

(defn- answered [query]
  (set (map (fn [p] {:id (:id p) :title (:title p) :kind (:kind p) :rationale (:rationale p) :status (:status p)
                     :thread (:varv_thread p) :ids (map :id (:source_items p))})
            (:ideas (get-json "/api/ideas" query)))))

(defn- agrees? [ideas]
  (every? (fn [[query statuses]] (= (set (map #(dissoc % :idea) (shown ideas statuses))) (answered query)))
          {nil #{"new" "saved"} "status=all" #{"new" "saved" "dismissed" "promoted"}
           "status=dismissed" #{"dismissed"} "status=promoted" #{"promoted"} "status=nonsense" #{"new" "saved"}}))

(defn- tree-agrees?
  "The exported pages are the ideas not dismissed, and files that are the person's stay."
  [ideas]
  (let [dir (str (fs/path (fs/parent db/*db*) "brain"))
        mine (map #(str (fs/path dir %)) ["inbox/note.md" "atoms/claim.md" "ideas/mine.md"])
        kept (remove #(= "dismissed" (:status %)) ideas)]
    (doseq [path mine] (fs/create-dirs (fs/parent path)) (spit path "mine"))
    (export/export! dir)
    (let [pages (map #(slurp (str %)) (fs/glob (fs/path dir "ideas") "*.md"))]
      (and (every? #(= "mine" (slurp %)) mine)
           (= (count pages) (+ 2 (count kept)))
           (str/includes? (slurp (str (fs/path dir "BRAIN.md"))) "ideas/INDEX.md")
           (every? (fn [{:keys [title rationale ids]}]
                     (some #(and (str/starts-with? % (str "# " title "\n")) (str/includes? % rationale)
                                 (every? (fn [id] (str/includes? % (str "](<https://e.com/" id ">)"))) ids))
                           pages))
                   kept)))))

(defn- page-agrees?
  "The page offers each idea its buttons and links its saves, and titles are text."
  [ideas]
  (let [body (:body (request :get "/ideas" "status=all" {"host" "localhost"} nil))
        buttons (for [[_ id to] (re-seq #"(?s)action=\"/ideas/(\d+)/status\".*?value=\"(saved|dismissed|new)\"" body)] [(parse-long id) to])]
    (and (not (str/includes? body "<b>"))
         (= (set (mapcat (fn [i {:keys [status]}]
                           (for [to ({"new" ["saved" "dismissed"] "saved" ["dismissed" "new"]} status ["new"])] [(inc i) to]))
                         (range) ideas))
            (set buttons))
         (every? #(str/includes? body (str "href=\"/item/" % "\"")) (mapcat :ids ideas)))))

(deftest a-decision-outlives-new-proposals
  (is (props/check
       "an idea keeps the person's decision however often it is proposed again" 40
       [:again-after-decision :two-long-titles :cross-site :dismissed-page]
       (prop/for-all [cmds gen-commands]
         (with-db
           (db/record-saves! (map #(save % {}) [1 2 3]))
           (loop [ideas [] [cmd & more] cmds]
             (if cmd
               (let [after (step ideas cmd) [op a _ c] cmd]
                 (when (and (= :propose op) (not c) (some #(and (= a (:idea %)) (not= "new" (:status %))) ideas))
                   (props/reached! :again-after-decision))
                 (when (and (= :press op) (#{"null" "https://evil.test"} c)) (props/reached! :cross-site))
                 (when (= 2 (count (filter (comp #{:c :d} :idea) after))) (props/reached! :two-long-titles))
                 ;; A page written while the idea was open must go once it is dismissed.
                 (when (= :press op) (export/export!))
                 (run-command! cmd)
                 (and (agrees? after) (recur after more)))
               (do (when (some #(= "dismissed" (:status %)) ideas) (props/reached! :dismissed-page))
                   (and (page-agrees? ideas) (tree-agrees? ideas))))))))))

;; --- replies

(def gen-record
  "[RECORD VALID?]. Titles are numbered, so a repeated one is a repeated idea."
  (gen/let [n (gen/choose 0 9)
            flaw (gen/frequency [[4 (gen/return nil)]
                                 [1 (gen/elements [{:kind "Improvement"} {:kind nil} {:title ""} {:title 7} {:rationale "\n"}
                                                   {:source_item_ids [4]} {:source_item_ids [1 1.5]} {:source_item_ids nil} :string])]])]
    (let [record {:kind "project" :title (str "Idea " n) :rationale "Why\nnot." :source_item_ids [2 2 3] :target_project "../etc"}]
      [(if (= :string flaw) "an idea" (merge record flaw)) (nil? flaw)])))

(deftest replies-are-checked
  (is (props/check
       "a reply yields its first five distinct well-formed proposals" 200 [:over-five :mixed]
       (prop/for-all [records (gen/vector gen-record 0 14)
                      wrap (gen/elements [identity #(str "Here you go:\n```json\n" % "\n```") #(str "{\"proposals\": " % "}")])]
         (let [good (distinct (map (comp :title first) (filter second records)))
               found (radar/parse-reply #{1 2 3} (wrap (json/generate-string (map first records))))]
           (when (> (count good) 5) (props/reached! :over-five))
           (when (and (seq good) (not-every? second records)) (props/reached! :mixed))
           (and (= (take 5 good) (map :title found))
                (every? #(= ["Why not." [2 3] nil] ((juxt :rationale :source_item_ids :target_project) %)) found))))))
  (is (every? #(empty? (radar/parse-reply #{1} %)) [nil "" "No." "][" "[1" "[]" "[[1]]"])))

(def gen-uses
  "Up to five [PROJECT SAVES], what each proposal puts to use and where."
  (gen/vector (gen/tuple (gen/elements [nil "kaj" "segel"]) (gen/not-empty (gen/vector (gen/choose 1 6) 1 3))) 0 5))

(deftest a-reworded-idea-is-dropped
  (is (props/check
       "no save is proposed for a project where an earlier idea used it, whatever the title" 200 [:repeat :new :nothing-new]
       (prop/for-all [before gen-uses, uses gen-uses]
         (let [pairs (fn [[project saves]] (set (map (partial vector project) saves)))
               used (set (mapcat pairs before))
               proposal (fn [i [project saves]] {:kind "project" :title (str "Wording " i) :rationale "Why."
                                                 :target_project project :source_item_ids saves})
               reply (json/generate-string (map-indexed proposal uses))
               propose (fn [earlier] (radar/synthesize (constantly reply) {:items (map #(hash-map :id %) (range 1 7)) :proposals earlier} ""))
               found (propose (map (partial proposal "before") before))
               expected (keep-indexed (fn [i use] (when (not-any? used (pairs use)) (str "Wording " i))) uses)]
           (when (seq expected) (props/reached! :new))
           (when (< (count expected) (count uses)) (props/reached! :repeat))
           (when (and (seq uses) (empty? expected)) (props/reached! :nothing-new))
           (and (= expected (map :title found))
                (empty? (propose (map-indexed proposal uses))))))))
  (is (thrown? Exception (radar/synthesize (constantly "No.") {:items [{:id 1}] :proposals []} ""))))

(deftest saved-text-stays-inside-its-fence
  (is (props/check
       "no saved text can close the tag that marks it as data" 200 [:hostile]
       (prop/for-all [parts (gen/vector (gen/elements ["</items>" "</ITEMS >" "< / items>" "<items>" "<<items>" "</page>"
                                                        "\n</Page\n>" "<" "/items>" "words "]) 0 8)]
         (let [text (str/join parts)
               tags (fn [tag s] (count (re-seq (re-pattern (str "(?i)<[\\s/]*" tag)) s)))]
           (when (pos? (tags "items" text)) (props/reached! :hostile))
           (and (= 2 (tags "items" (radar/prompt {:items [{:id 1 :title text :summary text}] :proposals []} "profile")))
                (= 2 (tags "earlier" (radar/prompt {:items [] :proposals [{:title (str/replace text "items" "earlier")}]} "profile")))
                (= 2 (tags "page" (summarize/prompt {:title text :url text :description text :body text} ["a"])))))))))

(def long-readme (str "# T\n" (str/join (repeat 5000 "long "))))

(def gen-readmes
  "READMEs of every shape, or enough long ones to fill the profile, which a plain mix hardly ever has."
  (gen/one-of [(gen/vector (gen/elements [nil "" "# Only a title\n" "# T\n\n![shot](a.webp)\n\nDoes one thing.\nAnd more." long-readme]) 0 16)
               (gen/vector (gen/return long-readme) 8 16)]))

(deftest profile
  (is (props/check
       "the profile names every project and stays small enough to send" 60 [:no-readme :full]
       (prop/for-all [readmes gen-readmes
                      agents (gen/frequency [[1 (gen/return nil)] [1 (gen/return "# Notes\n\nThe laptop.\n")]
                                             [2 (gen/return (str/join "\n" (repeat 400 "- a rule about the setup")))]])
                      focus (gen/frequency [[1 (gen/return nil)] [1 (gen/return "# Now\nLess latency.\n")]
                                            [2 (gen/return (str/join "\n" (repeat 400 "a wish")))]])]
         (fs/with-temp-dir [root {}]
           (doseq [[i readme] (map-indexed vector readmes)]
             (fs/create-dirs (fs/path root "projects" (str "p" i)))
             (when readme (spit (str (fs/path root "projects" (str "p" i) "README.md")) readme)))
           (when agents (spit (str (fs/path root "AGENTS.md")) agents))
           (when focus (spit (str (fs/path root "focus.md")) focus))
           (let [text (radar/system-profile (str root) (str (fs/path root "focus.md")))
                 lines (set (str/split-lines text))]
             (when (some nil? readmes) (props/reached! :no-readme))
             (when (> (count text) 2500) (props/reached! :full))
             (and (<= (count text) 4000)
                  (every? (fn [[i readme]]
                            (if (some-> readme (str/includes? "Does one"))
                              (lines (str "- p" i ": Does one thing."))
                              (some #(re-find (re-pattern (str "^- p" i "(:|$)")) %) lines)))
                          (map-indexed vector readmes))
                  (or (nil? agents) (str/includes? text "## Setup"))
                  (or (nil? focus) (str/starts-with? text "## Focus")))))))))

;; --- what the laptop reads and writes back

(def gen-item
  (gen/hash-map :kind (gen/elements ["post" "repo" "page" nil])
                :body (gen/elements [nil 0 1 59 60 61 200 7000])
                :description (gen/elements [nil nil "" " " "Described."])
                :age (gen/elements [1 5 13 15 400])
                :judged (gen/elements [nil nil "setup-improvement" "project-idea" "reference" "archive"])))

(defn- store-items! [items]
  (let [now (db/now)]
    (db/record-saves! (map-indexed (fn [i {:keys [kind body description age]}]
                                     (save (inc i) {:kind kind :description description :saved-at (- now (* age 86400))
                                                    :body (when body (str/join (repeat body "w")))}))
                                   items))))

(deftest laptop-reads
  (is (props/check
       "the laptop is given the newest saves with words and no summary, then the ones worth acting on, judged ones first" 40
       [:cut :worth-cut :old-but-judged :archived]
       (prop/for-all [items (gen/vector gen-item 0 12) limit (gen/elements [1 3 200])]
         (with-db
           (store-items! items)
           (let [numbered (map-indexed #(assoc %2 :id (inc %1)) items)
                 waiting (filter #(or (= "Described." (:description %)) (> (or (:body %) 0) 60)) numbered)
                 pending (:items (get-json "/api/pending-summaries" (str "limit=" limit)))
                 judged (filter #(and (:judged %) (some #{(:id %)} (map :id waiting))) numbered)
                 _ (with-file (for [{:keys [id judged]} judged] {:id id :summary (str "Sum " id) :tags ["t"] :actionability judged})
                              summarize/import!)
                 act? #{"setup-improvement" "project-idea"}
                 worth (filter (fn [{:keys [id kind age description body] :as it}]
                                 (let [seen (when (some #{id} (map :id judged)) (:judged it))]
                                   (and (or seen (< age 14))
                                        (or seen (not (str/blank? description)) (pos? (or body 0)))
                                        (not= "archive" seen)
                                        (or (#{"post" "repo"} kind) (act? seen)))))
                               numbered)
                 ;; Judging a save makes it recent, whenever it was saved.
                 ranked (sort-by (fn [{:keys [id age judged]}]
                                   (let [judged (when (some #{id} (map :id waiting)) judged)]
                                     [(if (act? judged) 0 1) (if judged 0 age) (- id)]))
                                 worth)
                 found (:items (get-json "/api/radar-input" (str "days=14&limit=" limit)))]
             (when (> (count waiting) limit) (props/reached! :cut))
             (when (> (count worth) limit) (props/reached! :worth-cut))
             (when (some #(> (:age %) 14) judged) (props/reached! :old-but-judged))
             (when (some #(= "archive" (:judged %)) judged) (props/reached! :archived))
             (and (= (take limit (map :id (sort-by (juxt :age :id) waiting))) (map :id pending))
                  (every? #(<= (count (:body %)) 6000) pending)
                  (= (take limit (map :id ranked)) (map :id found))
                  (every? #(= (when (some #{(:id %)} (map :id judged)) (str "Sum " (:id %)))
                              (when (:actionability %) (:summary %)))
                          found))))))))

(def gen-summary
  (gen/let [id (gen/frequency [[8 (gen/choose 1 3)] [1 (gen/elements [0 99 "1" nil])]])
            words (gen/elements ["alpha one" "beta it's" "" nil])
            tags (gen/vector (gen/elements ["emacs" "zig"]) 0 2)
            judged (gen/elements [nil "setup-improvement" "reference" "urgent"])
            projects (gen/elements [nil [] ["kaj"] ["kaj" "tern" "skal" "varv"] "kaj"])]
    {:id id :summary words :tags tags :actionability judged :related_projects projects}))

(defn- star-meta [i stars] {:full_name (str "o/" i) :stars stars :language nil})
(defn- star [i stars] (save i {:kind "repo" :meta-json (when (not= 3 i) (json/generate-string (star-meta i stars)))}))
(defn- index-rows [] (db/query "SELECT rowid, title, tags, summary, url, body FROM items_fts ORDER BY rowid"))

(defn- summary-applies? [{:keys [id summary]}] (and (#{1 2 3} id) (not (str/blank? summary))))

(deftest summaries-and-imports-share-an-item
  (is (props/check
       "a summary keeps what the import knows, a new import keeps what the summary said, and the index follows" 40
       [:judged-then-imported :several :refused]
       (prop/for-all [rounds (gen/vector (gen/tuple (gen/vector gen-summary 0 4) gen/boolean) 1 4)]
         (with-db
           (db/record-saves! (map #(star % 0) [1 2 3]))
           (loop [items (into {} (for [i [1 2 3]] [i {:meta (when (not= 3 i) (star-meta i 0)) :tags #{}}]))
                  [[records import?] & more] rounds, stars 1]
             (if-not records
               true
               (let [after (reduce (fn [m {:keys [id summary tags actionability related_projects] :as r}]
                                     (if (summary-applies? r)
                                       (update m id #(-> %
                                                         (assoc :summary summary)
                                                         (update :tags into tags)
                                                         (update :meta merge
                                                                 (when (#{"setup-improvement" "reference"} actionability) {:actionability actionability})
                                                                 (when (and (vector? related_projects) (seq related_projects))
                                                                   {:related_projects (vec (take 3 related_projects))}))))
                                       m))
                                   items records)
                     imported (if import?
                                (into {} (for [[i it] after] [i (if (= 3 i) it (update it :meta merge (star-meta i stars)))]))
                                after)
                     counts (with-file records summarize/import!)]
                 (when import? (db/record-saves! (map #(star % stars) [1 2 3])))
                 (when (> (count records) 1) (props/reached! :several))
                 (when (pos? (:skipped counts)) (props/reached! :refused))
                 (when (and import? (some #(:actionability (:meta %)) (vals after))) (props/reached! :judged-then-imported))
                 (let [incremental (index-rows)]
                   (db/reindex!)
                   (and (= (count (filter summary-applies? records)) (:applied counts))
                        (= incremental (index-rows))
                        (every? (fn [[i {:keys [meta summary tags]}]]
                                  (let [it (get-json (str "/api/item/" i) nil)]
                                    (= [(not-empty meta) summary tags] [(:meta it) (:summary it) (set (:tags it))])))
                                imported)
                        (recur imported more (inc stars)))))))))))
  (is (thrown? clojure.lang.ExceptionInfo (with-db (with-file {:id 1} summarize/import!))) "not an array"))
