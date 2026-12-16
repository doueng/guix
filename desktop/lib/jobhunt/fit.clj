(ns jobhunt.fit
  (:require [clojure.string :as str]))

(def topics
  [{:id :payments :label "payments" :re #"\bpayments?\b|\bcard[- ]?(issuing|acquiring|data)\b|\bacquir(ing|er)\b|\bcheckout\b|\bpsp\b" :weight 1.5}
   {:id :fintech :label "fintech or banking" :re #"\bfintech\b|\bbank(ing)?\b|\bfinancial services\b|\bledger\b" :weight 0.5}
   {:id :compliance :label "compliance" :re #"\bcomplian\w*|\bregulat\w*|\bpci\b|\baudit\w*" :weight 1}
   {:id :clojure :label "Clojure" :re #"\bclojure(script)?\b" :weight 2}
   {:id :java :label "Java" :re #"\bjava\b(?!script)|\bjvm\b|\bspring\b" :weight 1}
   {:id :go :label "Go" :re #"\bgolang\b|\bgo\s*(,|/|\)|and|or)|(,|/|\(|and|or|in)\s*go\b" :weight 1}
   {:id :python :label "Python" :re #"\bpython\b" :weight 0.5}
   {:id :ai :label "LLMs and agents" :re #"\bllms?\b|\bai agents?\b|\bagentic\b|\blangchain\b|\blanggraph\b|\bevals?\b" :weight 1}
   {:id :platform :label "APIs and client libraries" :re #"\bapis?\b|\bsdks?\b|\bclient librar\w*|\bplatform\b" :weight 0.5}
   {:id :distributed :label "distributed systems" :re #"\bdistributed systems?\b|\bmicro-?services?\b|\bhigh[- ]scale\b|\bat scale\b" :weight 0.5}
   {:id :aws :label "AWS" :re #"\baws\b|\bdynamodb\b|\bterraform\b" :weight 0.5}
   {:id :oncall :label "on-call and reliability" :re #"\bon-?call\b|\bincident\w*|\breliability\b|\bobservability\b" :weight 0.5}
   {:id :security :label "security" :re #"\bsecurity\b|\bencrypt\w*|\btokeni[sz]ation\b" :weight 0.5}
   {:id :mentoring :label "mentoring" :re #"\bmentor\w*|\bonboard\w*" :weight 0.25}
   {:id :kotlin :label "Kotlin" :re #"\bkotlin\b"}
   {:id :scala :label "Scala" :re #"\bscala\b"}
   {:id :rust :label "Rust" :re #"\brust\b"}
   {:id :cpp :label "C++" :re #"c\+\+"}
   {:id :csharp :label "C# or .NET" :re #"\bc#|\.net\b"}
   {:id :ruby :label "Ruby" :re #"\bruby\b|\brails\b"}
   {:id :elixir :label "Elixir" :re #"\belixir\b|\berlang\b"}
   {:id :php :label "PHP" :re #"\bphp\b"}
   {:id :typescript :label "TypeScript (professional)" :re #"\btypescript\b|\bnode\.?js\b"}
   {:id :frontend :label "front-end (React)" :re #"\breact\b|\bfront[- ]?end\b|\bfull[- ]?stack\b"}
   {:id :kubernetes :label "Kubernetes" :re #"\bkubernetes\b|\bk8s\b" :gap 0.25}
   {:id :gcp :label "GCP" :re #"\bgcp\b|\bgoogle cloud\b" :gap 0.25}
   {:id :kafka :label "Kafka" :re #"\bkafka\b" :gap 0.25}
   {:id :ml :label "ML research (PyTorch)" :re #"\bpytorch\b|\btensorflow\b|\bmachine learning research\b|\bphd\b"}
   {:id :healthtech :label "health-tech" :re #"\bhealth\s?tech\b|\bmedical devices?\b|\bclinical\b"}])

(def cv-evidence
  {:payments #"payment" :fintech #"payment|pci" :compliance #"compliance|regulat|pci"
   :clojure #"clojure" :java #"\bjava\b" :go #"\bgo\b" :python #"python"
   :ai #"langchain|llm|agent" :platform #"api|client librar|sdk" :distributed #"distributed|micro-services"
   :aws #"aws" :oncall #"on-call|incident" :security #"security|encrypt" :mentoring #"mentor"
   :kotlin #"kotlin" :scala #"\bscala\b" :rust #"\brust\b" :cpp #"c\+\+" :csharp #"c#|\.net"
   :ruby #"\bruby\b" :elixir #"elixir" :php #"\bphp\b" :typescript #"typescript"
   :frontend #"react|front-end" :kubernetes #"kubernetes" :gcp #"\bgcp\b" :kafka #"kafka"
   :ml #"pytorch|tensorflow" :healthtech #"health"})

(defn cv-has? [cv id] (boolean (some-> (cv-evidence id) (re-find (:text cv)))))

(defn mentions [text]
  (let [t (str/lower-case (str text))]
    (set (keep #(when (re-find (:re %) t) (:id %)) topics))))

(def excluded-title
  #"(?i)\b(intern(ship)?|graduate|junior|apprentice|director|vp|vice president|head of|manager|recruit\w*|sales|account executive|designer|marketing|counsel|analyst|scientist|researcher|research engineer|machine learning|ml engineer|ios|android|mobile|front[- ]?end|qa|test engineer|support engineer|solutions engineer|sales engineer|data engineer|analytics engineer|security engineer|assurance|offensive|implementation|integration engineer|partner|solutions?|it engineer|hardware|firmware|embedded|electrical|mechanical)\b")

(def wanted-title
  #"(?i)\b(engineer|developer|programmer|swe)\b")

(defn title-ok? [title]
  (boolean (and (re-find wanted-title (str title)) (not (re-find excluded-title (str title))))))

(def uk-or-europe #"(?i)\b(london|united kingdom|uk|england|britain|gb|europe|emea|eu|cet|gmt|bst|worldwide|anywhere|global)\b")
(def elsewhere-only #"(?i)\b(us|usa|u\.s\.|united states|north america|americas|canada|latam|apac)[- ](only|based|residents? only)\b|\bmust (be )?(located|based|reside) in the (us|usa|u\.s\.|united states)\b|\bauthori[sz]ed to work in the (us|u\.s\.|united states)\b")

(def other-country-title
  #"\b(Canada|US|USA|United States|LATAM|APAC|India|Brazil|Mexico|Australia|Singapore|Germany|France|Spain|Poland)\b")

(defn location-ok? [{:keys [role location remote? text]}]
  (let [loc (str location)
        places (str/trim (str/replace loc #"(?i)remote|fully|hybrid|on-?site|[-:,;()|/]" " "))]
    (cond
      (re-find other-country-title (str role)) false
      (re-find #"(?i)london|united kingdom|\buk\b|england" loc) true
      (and (re-find #"(?i)remote" loc) (re-find uk-or-europe loc)) (not (re-find elsewhere-only (str text)))
      (and (or remote? (re-find #"(?i)remote" loc)) (str/blank? places))
      (not (re-find elsewhere-only (str text)))
      :else false)))

(defn- words [s] (set (re-seq #"[a-z][a-z0-9+#.-]{2,}" (str/lower-case (str s)))))

(def stop (words "the and for with that this from have has our your you are was were will into over under their them they its not but all any can more than such also used using built building who what when where which while about across team teams work worked working services service engineer engineers years year"))

(defn proof [cv role-text]
  (let [want (mentions role-text)
        rw (apply disj (words role-text) stop)
        score (fn [b] (+ (* 3 (count (filter want (mentions b))))
                         (count (filter rw (apply disj (words b) stop)))))]
    (->> (:bullets cv)
         (map-indexed (fn [i b] [(- (score b)) i b]))
         sort
         (take 2)
         (mapv #(nth % 2)))))

(defn- gap-topics [cv role-text]
  (->> topics
       (filter #((mentions role-text) (:id %)))
       (remove #(cv-has? cv (:id %)))))

(defn gaps [cv role-text]
  (mapv :label (gap-topics cv role-text)))

(defn score [cv {:keys [role location text]}]
  (let [all (str role " " text)
        shared (filter #(and ((mentions all) (:id %)) (:weight %) (cv-has? cv (:id %))) topics)
        gap-cost (reduce + 0 (map #(:gap % 0.75) (gap-topics cv all)))
        raw (+ 3
               (min 4 (reduce + 0 (map :weight shared)))
               (if (re-find #"(?i)backend|back-end|platform|payments|infrastructure|software engineer|developer" (str role)) 1 0)
               (if (re-find #"(?i)\bsenior\b|\bsr\.?\b" (str role)) 0.5 0)
               (if (re-find #"(?i)london" (str location)) 1 0)
               (- (min 3 gap-cost)))]
    (-> (Math/round (double raw)) (max 1) (min 10) int)))

(defn- sentences [text]
  (->> (str/split (str text) #"(?<=[.!?])\s+|\n+|\s+[•·]\s+")
       (map str/trim)
       (remove str/blank?)))

(defn wants [text]
  (let [hits (->> (sentences text)
                  (map #(str/replace % #"^[\s•·*–-]+" ""))
                  (remove #(str/ends-with? % ":"))
                  (filter #(re-find #"(?i)\b(experience|you have|you've|proficien\w*|familiar\w*|knowledge of|years of|background in|track record|comfortable with|expertise)\b" %))
                  (filter #(< 20 (count %) 260))
                  distinct
                  (take 3))]
    (str/join "\n" (map #(str "• " %) hits))))

(defn assess [cv role]
  (let [all (str (:role role) " " (:text role))]
    (assoc role
           :fit (score cv role)
           :proof (proof cv all)
           :gaps (gaps cv all)
           :wants (or (not-empty (:wants role)) (wants (:text role))))))
