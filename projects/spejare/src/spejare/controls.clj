(ns spejare.controls
  "Numbered AT-SPI/DOM control snapshot formatting, DSL parser, and strict
  index+name+row resolver with explicit secret (`password`) and payment (`buy`)
  commitment boundaries for `spejare.broker` / `spejare-gate`."
  (:require [clojure.string :as str]
            [spejare.keys :as keys]
            [spejare.redact :as redact]
            [spejare.risk :as risk]))

(def ^:private secret-control-re
  #"(?i)\b(?:passw(?:or)?d|passcode|pin|cvv|cvc|security\s+code|secret|api[\s_-]?key|token|credit\s+card|card\s+number)\b")

(defn- escape-quoted [s]
  (-> (str s)
      (str/replace "\\" "\\\\")
      (str/replace "\"" "\\\"")
      (str/replace #"\p{Cntrl}+" " ")
      str/trim))

(defn- unescape-quoted [s]
  (-> (str s)
      (str/replace "\\\"" "\"")
      (str/replace "\\\\" "\\")))

(defn secret-control?
  "Whether CONTROL holds a secret value that must never be echoed into prompts."
  [{:keys [secret role name]}]
  (boolean
   (or secret
       (= :password (if (keyword? role) role (some-> role str/lower-case keyword)))
       (re-find secret-control-re (str name)))))

(defn normalize-controls
  "Normalize a sequence of control maps so each has a 1-based integer :id,
  keyword :role, trimmed :name, and optional :row/:value/:checked/:rect."
  [controls]
  (vec
   (map-indexed
    (fn [idx c]
      (let [id (if (and (int? (:id c)) (pos? (:id c))) (:id c) (inc idx))
            role (cond
                   (keyword? (:role c)) (:role c)
                   (string? (:role c)) (keyword (str/lower-case (str/trim (:role c))))
                   :else :control)
            nm (str/trim (str (:name c)))
            row (some-> (:row c) str str/trim not-empty)]
        (cond-> (assoc c :id id :role role :name nm)
          row (assoc :row row)
          (not row) (dissoc :row))))
    controls)))

(defn format-control
  "Render one normalized control as a compact numbered line, redacting secrets."
  ([control] (format-control control []))
  ([{:keys [id role name value checked row] :as control} env-secrets]
   (let [base (str id " " (clojure.core/name role) " \"" (escape-quoted name) "\"")
         with-row (if (not (str/blank? row))
                    (str base " in \"" (escape-quoted row) "\"")
                    base)
         with-check (if (some? checked)
                      (str with-row (if checked " [on]" " [off]"))
                      with-row)]
     (if (some? value)
       (let [shown (if (secret-control? control)
                     "[redacted]"
                     (redact/scrub env-secrets (str value)))]
         (str with-check " = \"" (escape-quoted shown) "\""))
       with-check))))

(defn format-controls
  "Render a snapshot of controls as numbered lines suitable for a model prompt.
  Never leaks secret control values or env secrets."
  ([controls] (format-controls controls []))
  ([controls env-secrets]
   (str/join "\n" (map #(format-control % env-secrets) (normalize-controls controls)))))

(def ^:private qstr "\"((?:\\\\.|[^\"\\\\])*)\"")

(def ^:private re-press
  (re-pattern (str "^press\\s+(\\d+)\\s+" qstr "(?:\\s+in\\s+" qstr ")?$")))

(def ^:private re-check
  (re-pattern (str "^check\\s+(\\d+)\\s+" qstr "(?:\\s+in\\s+" qstr ")?\\s+(on|off)$")))

(def ^:private re-value-verb
  (re-pattern (str "^(fill|enter|choose|buy)\\s+(\\d+)\\s+" qstr "(?:\\s+in\\s+" qstr ")?\\s*=\\s*" qstr "$")))

(def ^:private re-password
  (re-pattern (str "^password\\s+(\\d+)\\s+" qstr "(?:\\s+in\\s+" qstr ")?$")))

(def ^:private re-key
  #"^key\s+(\S+(?:\s*\+\s*\S+)*)$")

(def ^:private re-quoted-arg
  (re-pattern (str "^(window|find|open)\\s+" qstr "$")))

(defn parse-line
  "Parse a single numbered control DSL line. Returns a step map or nil if invalid."
  [raw]
  (let [s (str/trim (str raw))]
    (cond
      (str/blank? s) nil

      (= s "read") {:op :read}
      (= s "back") {:op :back}

      (str/starts-with? s "done:")
      {:op :done :answer (str/trim (subs s 5))}

      (str/starts-with? s "ask:")
      {:op :ask :question (str/trim (subs s 4))}

      :else
      (or
       (when-let [[_ n nm row] (re-matches re-press s)]
         (cond-> {:op :press :id (parse-long n) :name (unescape-quoted nm)}
           row (assoc :row (unescape-quoted row))))

       (when-let [[_ n nm row state] (re-matches re-check s)]
         (cond-> {:op :check :id (parse-long n) :name (unescape-quoted nm) :checked (= state "on")}
           row (assoc :row (unescape-quoted row))))

       (when-let [[_ verb n nm row val] (re-matches re-value-verb s)]
         (let [op (keyword verb)
               v (unescape-quoted val)]
           (cond-> {:op op :id (parse-long n) :name (unescape-quoted nm)}
             row (assoc :row (unescape-quoted row))
             (= op :buy) (assoc :item v)
             (not= op :buy) (assoc :value v))))

       (when-let [[_ n nm row] (re-matches re-password s)]
         (cond-> {:op :password :id (parse-long n) :name (unescape-quoted nm)}
           row (assoc :row (unescape-quoted row))))

       (when-let [[_ chord] (re-matches re-key s)]
         {:op :key :chord (str/trim chord)})

       (when-let [[_ verb arg] (re-matches re-quoted-arg s)]
         {:op (keyword verb) :arg (unescape-quoted arg)})))))

(defn parse-dsl
  "Parse newline- or semicolon-delimited DSL lines into {:ok true :steps [...]}
  or {:ok false :error :parse-error :line N :text s}."
  [script]
  (let [lines (->> (str/split-lines (str script))
                   (mapcat #(if (or (str/starts-with? (str/trim %) "done:")
                                    (str/starts-with? (str/trim %) "ask:")
                                    (re-find #"\"[^\"]*;[^\"]*\"" %))
                              [%]
                              (str/split % #";")))
                   (map-indexed (fn [i line] [(inc i) (str/trim line)]))
                   (remove (comp str/blank? second)))]
    (if (empty? lines)
      {:ok false :error :empty-script}
      (loop [[[line-no text] & more] lines acc []]
        (if-not line-no
          {:ok true :steps acc}
          (if-let [parsed (parse-line text)]
            (recur more (conj acc (assoc parsed :line line-no)))
            {:ok false :error :parse-error :line line-no :text text}))))))

(defn- rect-center [{:keys [x y w h]}]
  (when (and (number? x) (number? y) (number? w) (number? h) (pos? w) (pos? h))
    [(long (+ x (quot w 2))) (long (+ y (quot h 2)))]))

(defn- lookup-control
  "Strictly resolve (:id, :name, optional :row) against NORMALIZED controls.
  Never falls back to fuzzy matching if index, name, or row disagrees."
  [controls {:keys [id name row]}]
  (let [by-id (some #(when (= id (:id %)) %) controls)
        same-name (filter #(= name (:name %)) controls)]
    (cond
      (nil? by-id)
      {:error :unknown-control-index :id id :name name}

      (not= name (:name by-id))
      {:error :control-name-mismatch :id id :expected name :actual (:name by-id)}

      (and row (not= row (:row by-id)))
      {:error :control-row-mismatch :id id :expected-row row :actual-row (:row by-id)}

      (and (nil? row) (> (count same-name) 1) (some :row same-name))
      {:error :ambiguous-control :id id :name name :matches (count same-name)}

      :else
      {:control by-id})))

(defn- click-step [ctrl kind label & [extra]]
  (if-let [[cx cy] (rect-center (:rect ctrl))]
    {:ok (merge {:do :click
                 :target (str cx "," cy)
                 :kind kind
                 :label label
                 :control-id (:id ctrl)}
                extra)}
    {:error :missing-control-rect :id (:id ctrl) :name (:name ctrl)}))

(def ^:private checkable-roles
  #{:checkbox :toggle :switch :radio :menuitemcheckbox :menuitemradio :check})

(defn- checkable? [ctrl]
  (or (some? (:checked ctrl)) (contains? checkable-roles (:role ctrl))))

(defn- risky-click [ctrl label & [extra]]
  (let [kind (risk/click-kind (:name ctrl))]
    (click-step ctrl kind label
                (merge (when (= :payment-confirm kind)
                         {:amount (risk/amount (:name ctrl))})
                       extra))))

(defn- resolve-one
  [controls {:keys [op name value item chord checked] :as step} {:keys [secret-resolver]}]
  (case op
    (:read :back :done :ask :window :find :open)
    {:broker [] :meta [step]}

    :key
    (if-let [k (keys/chord chord)]
      {:broker [{:do :press :keys [k]
                 :label (str "press " (str/lower-case chord))
                 :kind (risk/key-kind k)}]
       :meta []}
      {:error :invalid-key-chord :chord chord})

    (let [{:keys [control error] :as found} (lookup-control controls step)]
      (if error
        found
        (case op
          :press
          (let [c (risky-click control (str "press \"" name "\""))]
            (if (:error c) c {:broker [(:ok c)] :meta []}))

          :check
          (cond
            (not (checkable? control))
            {:error :wrong-control-role :id (:id control) :name name :role (:role control)}

            (and (some? (:checked control)) (= (boolean checked) (boolean (:checked control))))
            {:broker [] :meta [(assoc step :noop true)]}

            :else
            (let [c (risky-click control (str "check \"" name "\" " (if checked "on" "off")))]
              (if (:error c) c {:broker [(:ok c)] :meta []})))

          (:fill :enter)
          (let [c (risky-click control (str "focus \"" name "\""))
                ks (keys/text value)
                sel-all (keys/chord "ctrl+a")
                bs (keys/chord "backspace")
                enter-k (keys/chord "enter")]
            (cond
              (:error c) c
              (nil? ks) {:error :untypeable-text :id (:id control) :name name}
              :else
              {:broker (cond-> [(:ok c)
                                {:do :press :keys [sel-all] :kind (risk/key-kind sel-all) :label "select all"}
                                {:do :press :keys [bs] :kind (risk/key-kind bs) :label "clear field"}
                                (cond-> {:do :type :keys ks :kind :key-type
                                         :label (if (secret-control? control)
                                                  (str "type [redacted] into \"" name "\"")
                                                  (str "fill \"" name "\""))}
                                  (not (secret-control? control)) (assoc :text value))]
                         (= op :enter)
                         (conj {:do :press :keys [enter-k] :kind (risk/key-kind enter-k) :label "press enter"}))
               :meta []}))

          :choose
          (let [c (risky-click control (str "open \"" name "\""))
                ks (keys/text value)
                enter-k (keys/chord "enter")]
            (cond
              (:error c) c
              (nil? ks) {:error :untypeable-text :id (:id control) :name name}
              :else
              {:broker [(:ok c)
                        {:do :type :keys ks :text value :kind :key-type :label (str "choose \"" value "\"")}
                        {:do :press :keys [enter-k] :kind (risk/key-kind enter-k)
                         :label (str "press enter to choose \"" value "\"")}]
               :meta []}))

          :password
          (let [c (risky-click control (str "focus \"" name "\""))
                secret (when secret-resolver (secret-resolver control))
                ks (when (and (string? secret) (not (str/blank? secret))) (keys/text secret))]
            (cond
              (:error c) c
              (nil? secret) {:error :secret-unavailable :id (:id control) :name name}
              (nil? ks) {:error :untypeable-secret :id (:id control) :name name}
              :else
              ;; Never expose raw secret in :label; require :credential-inject biogate approval.
              {:broker [(:ok c)
                        {:do :type :keys ks :kind :credential-inject
                         :label (str "inject password into \"" name "\"")
                         :redacted true}]
               :meta []}))

          :buy
          (let [amount (risk/amount item)
                label (str "buy: " item " via \"" name "\"")
                c (click-step control :payment-confirm label
                              (cond-> {:item item}
                                amount (assoc :amount amount)))]
            (if (:error c) c {:broker [(:ok c)] :meta []})))))))

(defn resolve-steps
  "Compile parsed DSL STEPS against the current CONTROLS snapshot into
  `spejare.broker/control!` steps plus non-act meta/terminal steps.
  Refuses on any index/name/row mismatch, missing rect, or missing secret."
  ([parsed-steps controls] (resolve-steps parsed-steps controls {}))
  ([parsed-steps controls opts]
   (let [norm (normalize-controls controls)]
     (loop [[step & more] parsed-steps broker-steps [] meta-steps []]
       (if-not step
         {:ok true :steps broker-steps :meta meta-steps}
         (let [r (resolve-one norm step opts)]
           (if (:error r)
             (assoc r :ok false :line (:line step))
             (recur more
                    (into broker-steps (:broker r))
                    (into meta-steps (:meta r))))))))))

(defn compile-dsl
  "Convenience entry point: parse SCRIPT and resolve against CONTROLS."
  ([script controls] (compile-dsl script controls {}))
  ([script controls opts]
   (let [parsed (parse-dsl script)]
     (if-not (:ok parsed)
       parsed
       (resolve-steps (:steps parsed) controls opts)))))

(defn from-windows
  "The numbered snapshot of an observation's windows, for a desktop that has
  no control tree to offer. A private window keeps its number and its place,
  and loses its name."
  [{:keys [elements]}]
  (normalize-controls
   (map-indexed
    (fn [i {:keys [label class x y w h hidden]}]
      {:id (inc i)
       :role :window
       :name (if hidden "[hidden]" (or (not-empty label) (not-empty class) (str "window-" (inc i))))
       :row (when (and (not hidden) (not-empty class) (not= label class)) class)
       :rect {:x x :y y :w w :h h}
       :secret (boolean hidden)})
    elements)))
