#!/usr/bin/env snabb
;; jobhunt's offline tests (T313): CV parsing, fit scores, the location and
;; title filters, each source's parser, dedupe, the brief and Notion's
;; property encoding. No network and no Notion token.
(require '[babashka.classpath :as cp]
         '[babashka.fs :as fs]
         '[clojure.string :as str]
         '[clojure.test :refer [deftest is testing run-tests]])
(cp/add-classpath (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." "lib"))))
(require '[jobhunt.brief :as brief]
         '[jobhunt.cli :as cli]
         '[jobhunt.cv :as cv]
         '[jobhunt.fit :as fit]
         '[jobhunt.notion :as n]
         '[jobhunt.schema :as schema]
         '[jobhunt.sources :as src])

(def org "Backend engineer with six years on Uber's payments platform.
* Work experience
** Uber
:PROPERTIES:
:ROLE:     Software Engineer
:END:
- Designed, implemented and maintained the client SDKs in Java and Go that those teams used to call our services. More detail here.
- Re-encrypted over 600 million stored credit cards in under a week with no production impact. It kept us PCI-DSS compliant.
- Mentored and onboarded multiple engineers.
* Projects
** Research Lab
:PROPERTIES:
:ROLE:     Python, LangChain
:END:
A research agent built to learn LangChain and LangGraph properly. Each run plans.
* Skills
*Languages:* Java, Go, Python, Clojure
*Tools:* AWS, Terraform, DynamoDB
")

(def the-cv (cv/parse org))

(deftest cv-lines
  (is (= ["Designed, implemented and maintained the client SDKs in Java and Go that those teams used to call our services."
          "Re-encrypted over 600 million stored credit cards in under a week with no production impact."
          "Mentored and onboarded multiple engineers."
          "A research agent built to learn LangChain and LangGraph properly."]
         (:bullets the-cv))))

(def payments-role
  {:role "Senior Backend Engineer, Payments" :location "London"
   :text "You have experience building payments APIs in Java or Go. Card data, PCI compliance and encryption matter here."})

(def rails-role
  {:role "Software Engineer" :location "London"
   :text "You have years of Ruby on Rails, React front-end work, TypeScript and Kubernetes."})

(deftest fit-scores
  (let [good (fit/assess the-cv payments-role)
        poor (fit/assess the-cv rails-role)]
    (testing "a payments backend role in London fits better than a Rails and React one"
      (is (> (:fit good) (:fit poor)))
      (is (<= 8 (:fit good) 10))
      (is (<= 1 (:fit poor) 5)))
    (testing "gaps are what the role asks for and the CV lacks"
      (is (= [] (:gaps good)))
      (is (= #{"Ruby" "front-end (React)" "TypeScript (professional)" "Kubernetes"} (set (:gaps poor)))))
    (testing "proof is two CV lines, led by the Java and Go one for a role asking for Java or Go"
      (is (= 2 (count (set (:proof good)))))
      (is (every? (set (:bullets the-cv)) (:proof good)))
      (is (str/includes? (first (:proof good)) "Java and Go")))
    (testing "what they want quotes the advert's requirement sentences"
      (is (= "• You have experience building payments APIs in Java or Go." (:wants good))))))

(deftest titles
  (is (fit/title-ok? "Senior Software Engineer, Payments"))
  (is (fit/title-ok? "Backend Developer (Go)"))
  (is (not (fit/title-ok? "Engineering Manager, Payments")))
  (is (not (fit/title-ok? "Senior iOS Engineer")))
  (is (not (fit/title-ok? "Account Executive"))))

(deftest locations
  (is (fit/location-ok? {:location "London, UK"}))
  (is (fit/location-ok? {:location "Cardiff, London or Remote (UK)"}))
  (is (fit/location-ok? {:location "Remote: Anywhere in the World" :remote? true}))
  (is (fit/location-ok? {:location "Remote" :remote? true :text "Work from anywhere."}))
  (testing "remote, but only somewhere else"
    (is (not (fit/location-ok? {:location "US - Seattle" :remote? true :text "We hire across EMEA and the US."})))
    (is (not (fit/location-ok? {:location "Remote" :remote? true :text "This role is US-only."})))
    (is (not (fit/location-ok? {:location "Remote: USA" :remote? true})))
    (is (not (fit/location-ok? {:role "Senior Developer - Canada" :location "Remote: Anywhere in the World" :remote? true}))))
  (is (not (fit/location-ok? {:location "New York, NY"}))))

(deftest pay
  (is (= "£90k–£120k" (src/find-pay "Salary: £90k–£120k plus equity")))
  (is (= "$150,000" (src/find-pay "Base pay $150,000 a year")))
  (is (nil? (src/find-pay "Benefits worth $130 a month"))))

(deftest parsers
  (testing "Ashby"
    (is (= [{:company "Acme" :role "Backend Engineer" :url "https://jobs.ashbyhq.com/acme/1"
             :location "London; Remote (UK)" :remote? false :pay "£80K – £100K" :text "Go and payments."
             :posted "2026-12-01" :source "Company board"}]
           (src/parse-ashby "Acme" {:jobs [{:title "Backend Engineer" :jobUrl "https://jobs.ashbyhq.com/acme/1"
                                             :location "London" :secondaryLocations [{:location "Remote (UK)"}]
                                             :isRemote false :isListed true
                                             :compensation {:compensationTierSummary "£80K – £100K"}
                                             :descriptionPlain "Go and payments." :publishedAt "2026-12-01T09:00:00Z"}
                                           {:title "Hidden" :isListed false}]}))))
  (testing "Greenhouse escapes its HTML once more"
    (let [[r] (src/parse-greenhouse "Monzo" {:jobs [{:title "Senior Backend Engineer" :absolute_url "https://x/1"
                                                      :location {:name "London"}
                                                      :content "&lt;p&gt;Pay: £105,000 - £135,000&lt;/p&gt;&lt;ul&gt;&lt;li&gt;Go &amp;amp; Kafka&lt;/li&gt;&lt;/ul&gt;"
                                                      :updated_at "2026-11-30T10:00:00Z"}]})]
      (is (= "Pay: £105,000 - £135,000\n• Go & Kafka" (:text r)))
      (is (= "£105,000 - £135,000" (:pay r)))))
  (testing "Lever"
    (let [[r] (src/parse-lever "Metabase" [{:text "Backend Engineer" :hostedUrl "https://jobs.lever.co/m/1"
                                             :categories {:location "Remote"} :workplaceType "remote"
                                             :descriptionPlain "Clojure." :lists [{:text "You have" :content "<li>JVM</li>"}]
                                             :salaryRange {:min 100000 :max 150000 :currency "USD"} :createdAt 1796083200000}])]
      (is (= ["Backend Engineer" true "USD 100000–150000" "2026-12-01"] [(:role r) (:remote? r) (:pay r) (:posted r)]))))
  (testing "We Work Remotely's RSS"
    (let [[r] (src/parse-rss "<rss><item><title>Acme: Senior Go Developer</title><link>https://wwr/1</link><region>Anywhere in the World</region><description><![CDATA[<p>Pay $120,000</p>]]></description><pubDate>Thu, 03 Dec 2026</pubDate></item></rss>")]
      (is (= ["Acme" "Senior Go Developer" "https://wwr/1" "Remote: Anywhere in the World" "$120,000"]
             [(:company r) (:role r) (:url r) (:location r) (:pay r)]))))
  (testing "Hacker News: Company | Role | Location | REMOTE"
    (let [r (src/parse-hn-comment {:id 42 :created_at "2026-12-01T00:00:00Z"
                                   :text "Acme | Senior Backend Engineer | London | REMOTE (UK) | £90k-£110k<p>We build payments in Clojure."})]
      (is (= ["Acme" "Senior Backend Engineer" "London; REMOTE (UK)" true "£90k-£110k" "https://news.ycombinator.com/item?id=42"]
             [(:company r) (:role r) (:location r) (:remote? r) (:pay r) (:url r)])))
    (is (nil? (src/parse-hn-comment {:id 1 :text "Great thread, thanks!"})))))

(deftest dedupe-and-pick
  (let [mk (fn [co role url] (merge payments-role {:company co :role role :url url}))
        roles [(mk "Acme" "Senior Backend Engineer, Payments" "https://jobs.example.com/acme/1?utm=x")
               (mk "Acme" "Senior Backend Engineer, Payments" "https://jobs.example.com/acme/2")
               (mk "Acme" "Backend Engineer, Payments" "https://jobs.example.com/acme/3")
               (mk "Acme" "Staff Backend Engineer, Payments" "https://jobs.example.com/acme/4")
               (mk "Known" "Backend Engineer, Payments" "https://jobs.example.com/known/1")
               (merge rails-role {:company "Rails" :url "https://r/1"})]
        known #{(cli/norm-url "https://jobs.example.com/known/1/")}
        picked (cli/pick-new the-cv roles known {:min-fit 6 :max-new 12})]
    (testing "a known link, the same company and title twice, a third role at one company and a poor fit are all left out"
      (is (= ["https://jobs.example.com/acme/1?utm=x" "https://jobs.example.com/acme/3"] (mapv :url picked))))
    (is (= 1 (count (cli/pick-new the-cv roles known {:min-fit 6 :max-new 1}))))))

(deftest the-brief
  (let [shortlist [{"Company" "A" "Role" "x" "Fit" 7 "Status" "New" "Found" "2026-12-01"}
                   {"Company" "B" "Role" "x" "Fit" 9 "Status" "Applied" "Found" "2026-12-01"}
                   {"Company" "C" "Role" "x" "Fit" 7 "Status" "New" "Found" "2026-12-03"}
                   {"Company" "D" "Role" "x" "Fit" 8 "Status" "Drafted" "Found" "2026-11-20"}
                   {"Company" "E" "Role" "x" "Fit" 6 "Status" "To apply" "Found" "2026-12-04"}
                   {"Company" "F" "Role" "x" "Fit" 9 "Status" "New" "Found" "2026-12-02"}
                   {"Company" "F" "Role" "y" "Fit" 9 "Status" "New" "Found" "2026-12-02"}]
        offers [{"Who" "Ann" "Status" "Needs reply" "Received" "2026-12-02"}
                {"Who" "Bob" "Status" "Done" "Received" "2026-12-01"}
                {"Who" "Cat" "Status" "Needs reply" "Received" "2026-11-30"}]]
    (testing "a drafted application first, then the best fit, one role per company, a newer one winning a tie; applied ones are done"
      (is (= ["D" "F" "C"] (map #(get % "Company") (brief/top-roles shortlist)))))
    (is (= ["Cat" "Ann"] (map #(get % "Who") (brief/replies offers))))
    (testing "what to post: due posts, else the next one, else an idea"
      (is (= ["Due"] (map #(get % "Post") (:posts (brief/to-post [{"Post" "Due" "Date" "2026-12-04" "Status" "Drafted"}
                                                                  {"Post" "Later" "Date" "2026-12-09" "Status" "Idea"}
                                                                  {"Post" "Old" "Date" "2026-12-01" "Status" "Posted"}]
                                                                 "2026-12-04" [])))))
      (is (= ["Later"] (map #(get % "Post") (:posts (brief/to-post [{"Post" "Later" "Date" "2026-12-09" "Status" "Idea"}] "2026-12-04" [])))))
      (is (contains? #{"a" "b"} (:idea (brief/to-post [] "2026-12-04" ["a" "b"])))))
    (let [md (brief/markdown {:today "2026-12-04" :roles (brief/top-roles shortlist) :replies (brief/replies offers)
                              :post {:idea "Write about X"} :new-count 3})]
      (is (str/includes? md "## Apply today\n1. **D, x**, fit 8/10 (Drafted)\n2. **F, x**, fit 9/10 (New)"))
      (is (str/includes? md "- **Cat**"))
      (is (str/includes? md "An idea from your CV: Write about X"))
      (is (str/includes? md "added 3 new roles")))))

(deftest notion-values
  (testing "long text is split under Notion's 2000-character limit"
    (let [t (:rich_text (n/prop :text (apply str (repeat 4000 "a"))))]
      (is (= [1900 1900 200] (map #(count (get-in % [:text :content])) t)))))
  (is (= {:status {:name "New"}} (n/prop :status "New")))
  (is (= {"Company" "Acme" "Fit" 8 "Status" "New" :id "p1" :url "u"}
         (n/row {:id "p1" :url "u" :properties {:Company {:type "title" :title [{:plain_text "Ac"} {:plain_text "me"}]}
                                                  :Fit {:type "number" :number 8}
                                                  :Status {:type "status" :status {:name "New"}}}})))
  (is (= "42c44564fa038043be21e65ab72d8add"
         (schema/page-id "https://app.notion.com/p/doueng/Job-Hunt-HQ-42c44564fa038043be21e65ab72d8add?source=copy_links"))))

(deftest every-view-names-real-properties
  (doseq [d schema/databases, v (:views d)
          p (concat (keep :property (:sorts v)) (keep :property (tree-seq coll? seq (:filter v))) (keep v [:group-by :date]))]
    (is (contains? (:properties d) p) (str (:title d) " view " (:name v) " names " p))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
