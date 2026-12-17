(ns brygga.stream-test
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.properties :as prop]
            [brygga.gens.stream :as gens]
            [brygga.rex :as rex]))

(def block 3)
(def ^:private latin1 java.nio.charset.StandardCharsets/ISO_8859_1)

(defn marker [nonce] (str "\u001b_rex1;" nonce ";"))

(defn forged-nonce
  [nonce how]
  (case how
    :longer (str nonce "7")
    :shorter (if (> (count nonce) 1) (subs nonce 0 (dec (count nonce))) (str nonce "9"))
    :other (str (inc (bigint nonce)))))

(defn- item-text
  [nonce item]
  (let [m (marker nonce)
        apc (fn [payload] (str m (String. (.getBytes ^String (json/generate-string payload) "UTF-8") latin1) "\u001b\\"))]
    (case (first item)
      :vt (second item)
      :vt-partial (let [[_ t k] item] (str t (subs m 0 (min k (dec (count m))))))
      :resize (apc {:type "resize" :cols (nth item 1) :rows (nth item 2)})
      :msg (apc {:type "title" :text (second item)})
      :bad-json (str m (second item) "\u001b\\")
      :forged (let [[_ how text] item]
                (str (marker (forged-nonce nonce how))
                     (String. (.getBytes ^String (json/generate-string {:type "title" :text text}) "UTF-8") latin1)
                     "\u001b\\")))))

(defn- expected
  [nonce items]
  (->> items
       (keep (fn [it] (case (first it)
                        (:vt :vt-partial :forged) [:vt (item-text nonce it)]
                        :bad-json nil
                        :resize [:r (str block " " (nth it 1) " " (nth it 2))]
                        :msg [:msg {:type "title" :text (second it)}])))
       (partition-by #(= :vt (first %)))
       (mapcat (fn [run] (if (= :vt (ffirst run)) [[:vt (apply str (map second run))]] run)))
       (remove #(= [:vt ""] %))
       vec))

(defn valid?
  [{:keys [nonce items]}]
  (not (str/includes? (apply str (for [it items :when (#{:vt :vt-partial :forged} (first it))] (item-text nonce it)))
                      (marker nonce))))

(defn chunks
  ([text cuts] (chunks text cuts false))
  ([text cuts empty-chunks?]
   (let [n (count text)
         at (if (zero? n) [] (sort (distinct (map #(mod % (inc n)) cuts))))
         cs (map #(subs text %1 %2) (cons 0 at) (concat at [n]))]
     (if empty-chunks? (interpose "" (cons "" cs)) cs))))

(defn run-stream
  [{:keys [nonce items cuts empty-chunks]}]
  (let [sp (rex/splitter nonce)
        text (apply str (map #(item-text nonce %) items))
        feeds (vec (for [c (chunks text cuts empty-chunks)]
                     (let [parts (rex/feed! sp (.getBytes ^String c latin1))]
                       {:chunk c :parts parts :pending @(:pending sp)})))
        prefix (str block "\u0000")
        frame (fn [part] (let [[k x] (rex/stream-out block part)]
                           (case k
                             \d [:vt (let [s (String. ^bytes x latin1)] (when (str/starts-with? s prefix) (subs s (count prefix))))]
                             \r [:r x]
                             :msg [:msg x])))]
    {:feeds feeds
     :out (vec (for [f feeds p (:parts f)] (frame p)))
     :pending @(:pending sp)}))

(defn- merged [frames]
  (vec (mapcat (fn [run] (if (= :vt (ffirst run)) [[:vt (apply str (map second run))]] run))
               (partition-by #(= :vt (first %)) frames))))

(defn check
  [input]
  (if-not (valid? input)
    []
    (let [{:keys [out pending]} (run-stream input)
          m (marker (:nonce input))
          got (merged (cond-> out (seq pending) (conj [:vt pending])))
          want (expected (:nonce input) (:items input))]
      (cond-> []
        (not= want got) (conj [:order-or-content {:want want :got got}])
        (some #(nil? (second %)) out) (conj [:bytes-without-block out])
        (not (or (= "" pending)
                 (and (< (count pending) (count m)) (str/starts-with? m pending))
                 (and (str/starts-with? pending m) (not (str/includes? pending "\u001b\\")))))
        (conj [:held-back-too-much pending])))))

(defn observe
  [input]
  (let [{:keys [feeds out]} (run-stream input)
        m (marker (:nonce input))
        held (fn [p] (cond (= "" p) :none (str/starts-with? p m) :open-message :else :marker-prefix))
        kinds (mapv first out)]
    {:steps (for [{:keys [chunk parts pending]} feeds]
              {:state [(held pending) (min 3 (count parts))]
               :action (cond (str/includes? chunk m) :chunk-with-marker
                             (str/includes? chunk "\u001b") :chunk-with-esc
                             :else :chunk-plain)})
     :labels (cond-> #{}
               (some #(= :open-message (held (:pending %))) feeds) (conj :message-across-chunks)
               (some (fn [[a b]] (and (= :marker-prefix (held (:pending a))) (some bytes? (:parts b)))) (partition 2 1 feeds))
               (conj :prefix-released-as-vt)
               (some #(= [:vt :r :vt] %) (partition 3 1 kinds)) (conj :size-between-bytes)
               (some #(= [:r :r] %) (partition 2 1 kinds)) (conj :sizes-back-to-back)
               (some #(and (= :msg (first %)) (re-find #"[^\x00-\x7f]" (str (:text (second %))))) out) (conj :utf8-message))}))

(deftest property-the-stream-keeps-its-order-across-any-chunks
  (let [replay (some-> (System/getenv "PROP_SEED") parse-long)
        seed (or replay (System/currentTimeMillis))
        n (or (some-> (System/getenv "PROP_N") parse-long) 300)
        forged (atom 0)
        bad-json (atom 0)
        discarded (atom 0)
        labels (atom #{})
        r (tc/quick-check n (prop/for-all [input gens/gen-input]
                              (if-not (valid? input)
                                (do (swap! discarded inc) true)
                                (do (when (some #(= :forged (first %)) (:items input)) (swap! forged inc))
                                    (when (some #(= :bad-json (first %)) (:items input)) (swap! bad-json inc))
                                    (swap! labels into (:labels (observe input)))
                                    (empty? (check input)))))
                          :seed seed)
        want #{:message-across-chunks :prefix-released-as-vt :size-between-bytes :sizes-back-to-back :utf8-message}]
    (is (:pass? r) (str (pr-str (select-keys r [:seed :shrunk])) "\nReplay: PROP_SEED=" (:seed r)))
    (when (and (:pass? r) (not replay))
      (is (pos? @forged) "reach: no case carried a message under a forged nonce")
      (is (pos? @bad-json) "reach: no case carried a bad-json message")
      (is (< @discarded (quot n 5)) (str "too many valid? discards: " @discarded " of " n))
      (is (empty? (remove @labels want))
          (str "reach: missing labels " (pr-str (vec (remove @labels want))))))))
