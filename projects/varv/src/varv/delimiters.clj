(ns varv.delimiters
  "Heal unbalanced delimiters in the model's Clojure before it runs, as
  pi-sci's src/delimiters.ts does for codemode. Only two shapes are repaired:
  a form truncated near the end, and extra closers at the very end."
  (:require [clojure.string :as str]))

(def ^:private closer {\( \) \[ \] \{ \}})
(def ^:private opener {\) \( \] \[ \} \{})
(def ^:private max-trailing-nonblank-lines 10)
(def ^:private max-removed-closers 256)

(defn scan
  "The delimiter balance of S, ignoring strings, comments and character literals,
  and the lines where a form opens in column 1 inside another form."
  [s]
  (let [^String s (or s "")
        n (count s)]
    (loop [i 0 line 1 column 1 stack [] tops [] trailing-comment? false]
      (if (>= i n)
        {:balance (if (seq stack) {:kind :unclosed :stack stack} {:kind :balanced})
         :tops tops :trailing-comment? trailing-comment?}
        (let [c (.charAt s i)]
          (case c
            \newline (recur (inc i) (inc line) 1 stack tops false)
            \; (let [nl (str/index-of s "\n" i)
                     end (or nl n)]
                 (recur end line (+ column (- end i)) stack tops (nil? nl)))
            \" (let [end (loop [j (inc i)]
                            (cond (>= j n) nil
                                  (= \\ (.charAt s j)) (recur (+ j 2))
                                  (= \" (.charAt s j)) (inc j)
                                  :else (recur (inc j))))]
                 (if (nil? end)
                   {:balance {:kind :unclosed-string :line line :column column} :tops tops :trailing-comment? false}
                   (let [text (subs s i end)
                         newlines (count (filter #{\newline} text))]
                     (recur end (+ line newlines)
                            (if (pos? newlines) (- (count text) (str/last-index-of text "\n")) (+ column (count text)))
                            stack tops false))))
            \\ (if (and (< (inc i) n) (= \newline (.charAt s (inc i))))
                  (recur (+ i 2) (inc line) 1 stack tops false)
                  (recur (+ i 2) line (+ column 2) stack tops false))
            (\( \[ \{) (recur (inc i) line (inc column)
                             (conj stack {:char c :line line :column column})
                             (if (and (= 1 column) (seq stack)) (conj tops line) tops) false)
            (\) \] \}) (if (= (opener c) (:char (peek stack)))
                         (recur (inc i) line (inc column) (pop stack) tops false)
                         {:balance {:kind :stray :char c :line line :column column :index i} :tops tops :trailing-comment? false})
            (recur (inc i) line (inc column) stack tops false)))))))

(defn- balanced? [s] (= :balanced (get-in (scan s) [:balance :kind])))

(defn- close-truncation [s {:keys [balance tops trailing-comment?]}]
  (when (= :unclosed (:kind balance))
    (let [{:keys [line] :as outer} (first (:stack balance))
          trailing (->> (str/split s #"\n" -1) (drop line) (remove str/blank?) count)]
      (when (and (<= trailing max-trailing-nonblank-lines) (not-any? #(>= % line) tops))
        (let [closers (apply str (map (comp closer :char) (rseq (:stack balance))))]
          {:content (str s (when trailing-comment? "\n") closers)
           :note (format "appended `%s` to close the `%s` opened at line %d, column %d."
                         closers (:char outer) line (:column outer))})))))

(defn- remove-overclose [s {:keys [balance]}]
  (when-let [idx (:index balance)]
    (let [tail (subs s idx)]
      (when (every? #(or (#{\) \] \}} %) (Character/isWhitespace (char %))) tail)
        (let [removed (count (filter #{\) \] \}} tail))]
          (when (<= 1 removed max-removed-closers)
            (let [cleaned (str (subs s 0 idx) (apply str (remove #{\) \] \}} tail)))]
              (when (balanced? cleaned)
                {:content cleaned :note (str "removed " removed " extra trailing closing delimiter(s).")}))))))))

(defn repair
  "{:kind :clean} for balanced S, {:kind :repaired :content :note} when one of
  the two repairs balances it, and {:kind :unbalanced} otherwise."
  [s]
  (let [s (or s "")
        {:keys [balance] :as result} (scan s)]
    (if (= :balanced (:kind balance))
      {:kind :clean}
      (let [fix (or (close-truncation s result)
                    (when (= :stray (:kind balance)) (remove-overclose s result)))]
        (if (and fix (balanced? (:content fix)))
          {:kind :repaired
           :content (:content fix)
           :note (str "[auto-repair] Unbalanced delimiters: " (:note fix)
                      " If that placement is wrong, resend the corrected text.")}
          {:kind :unbalanced})))))
