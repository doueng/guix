(ns import-folger
  "Build a subject from a Folger Shakespeare TEIsimple file:
  bb tools/import_folger.clj IN.xml OUT.edn META.edn
  META.edn holds what the XML lacks: id, scene titles and themes."
  (:require [clojure.edn :as edn]
            [clojure.pprint :as pp]
            [clojure.string :as str]))

(defn- attrs [tag]
  (into {} (for [[_ k v] (re-seq #"([\w:.-]+)=\"([^\"]*)\"" tag)] [k v])))

(defn- unescape [s]
  (-> s (str/replace "&lt;" "<") (str/replace "&gt;" ">") (str/replace "&quot;" "\"")
      (str/replace "&apos;" "'") (str/replace "&amp;" "&")))

(defn- tokens
  "The XML as [:open name attrs] [:close name] [:text s], skipping the header."
  [xml]
  (let [body (subs xml (str/index-of xml "<body"))]
    (for [[_ close name rest text] (re-seq #"<(/?)([\w:]+)([^>]*)>|([^<]+)" body)
          :let [t (cond text [:text (unescape text)]
                        (= "/" close) [:close name]
                        (str/ends-with? rest "/") [:open name (attrs rest) true]
                        :else [:open name (attrs rest)])]
          :when (not (and text (str/blank? text) (not (str/includes? text " "))))]
      t)))

(defn- re-find* [s re] (re-find re s))

(defn- line-ref [n]
  (when n (str/replace n #"^SD " "")))

(defn lines
  "Every spoken line and stage direction in document order:
  {:ref :act :scene :n :speaker :kind :text}. Verse lines are <l>, prose lines
  start at <lb>, stage directions are <stage>."
  [xml]
  (let [out (transient [])
        st (volatile! {:speaker nil :kind nil :cur nil :in-speaker false :speaker-text "" :depth 0})
        flush! (fn [] (when-let [c (:cur @st)]
                        (let [text (str/trim (str/replace (:text c) #"\s+" " "))]
                          (when (seq text) (conj! out (assoc c :text text))))
                        (vswap! st assoc :cur nil)))
        start! (fn [n kind]
                 (flush!)
                 (let [r (line-ref n)
                       [a s l] (str/split r #"\." 3)]
                   (vswap! st assoc :cur {:ref (if (= kind :stage) (str "SD " r) r)
                                          :act (parse-long a) :scene (parse-long s)
                                          :n (if (= kind :stage) nil (parse-long l))
                                          :speaker (when-not (= kind :stage) (:speaker @st))
                                          :kind kind :text ""})))]
    (doseq [[k name a] (tokens xml)]
      (case k
        :open (case name
                "sp" (vswap! st assoc :speaker nil)
                "speaker" (vswap! st assoc :in-speaker true :speaker-text "")
                "l" (start! (get a "n") :verse)
                "lb" (start! (get a "n") :prose)
                "p" (vswap! st assoc :kind :prose)
                "stage" (start! (get a "n") :stage)
                ("w" "pc" "c") (do (let [n (get a "n") cur (:cur @st)]
                                      ;; A word numbered past its line starts that line (Folger splits a few <l>s this way).
                                      (when (and n cur (not= :stage (:kind cur)) (not (str/starts-with? n "SD")) (not= n (:ref cur)))
                                        (start! n (:kind cur))))
                                   (when (and (= "w" name) (some-> (:cur @st) :text (re-find* #"[,;:!?.]$")))
                                     (vswap! st update-in [:cur :text] str " "))
                                   (vswap! st update :depth inc))
                nil)
        :close (case name
                 "speaker" (vswap! st assoc :in-speaker false
                                   :speaker (str/trim (str/replace (:speaker-text @st) #"\s+" " ")))
                 ("l" "p" "stage" "sp") (flush!)
                 ("w" "pc" "c") (vswap! st update :depth dec)
                 nil)
        :text (let [{:keys [in-speaker cur depth]} @st]
                (cond (zero? depth) nil
                      in-speaker (vswap! st update :speaker-text str name)
                      cur (vswap! st update-in [:cur :text] str name)))))
    (flush!)
    (persistent! out)))

(defn cast-list
  "Characters from the castList: {:id :name :desc}."
  [xml]
  (let [cast (subs xml (str/index-of xml "<castList") (str/index-of xml "</castList>"))]
    (vec (for [[_ id body] (re-seq #"(?s)<castItem xml:id=\"([^\"]+)\"[^>]*>(.*?)</castItem>" cast)
               :let [text (fn [re] (some-> (re-find re body) second (str/replace #"<[^>]+>" "")
                                           (str/replace #"\s+" " ") str/trim))
                     name (text #"(?s)<role>(.*?)</role>")
                     desc (text #"(?s)<roleDesc>(.*?)</roleDesc>")]
               :when (seq name)]
           (cond-> {:id (str/replace id #"_[A-Z]+$" "") :name name}
             (seq desc) (assoc :desc desc))))))

(defn subject [xml meta]
  (let [ls (lines xml)
        spoken (remove #(= :stage (:kind %)) ls)
        scenes (->> spoken (partition-by (juxt :act :scene))
                    (map (fn [g] (let [{:keys [act scene]} (first g)]
                                   {:act act :scene scene
                                    :title (get-in meta [:scenes [act scene]] "")
                                    :first (:ref (first g)) :last (:ref (last g))
                                    :lines (count g)}))))]
    (merge (dissoc meta :scenes)
           {:units (vec scenes)
            :characters (cast-list xml)
            :lines ls})))

(defn -main [in out meta-file]
  (let [s (subject (slurp in) (edn/read-string (slurp meta-file)))]
    (spit out (str "{" (str/join "\n " (for [[k v] (dissoc s :lines)] (str (pr-str k) " " (pr-str v))))
                   "\n :lines\n [" (str/join "\n  " (map pr-str (:lines s))) "]}\n"))
    (println "wrote" out (count (:lines s)) "lines," (count (:units s)) "scenes," (count (:characters s)) "characters")))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
