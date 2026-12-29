(ns skal.parinfer
  (:require [clojure.string :as str]))

(def ^:private closer {\( \) \[ \] \{ \}})

(defn- delim? [c] (or (Character/isWhitespace (char c)) (= c \,) (#{\( \) \[ \] \{ \} \" \;} c)))

(defn scan
  "The reader state at pos in s: :stack, the open forms outermost first, each
  {:open i :ch \\( :kids [{:start :end :kind :atom|:coll|:string}]}, and
  where pos falls: :in-string?, :in-comment? with :comment where it starts,
  :escape? (right after a backslash that takes the next character)."
  [^String s pos]
  (let [pos (min pos (count s))
        add (fn [stack kid] (if (seq stack) (update-in stack [(dec (count stack)) :kids] conj kid) stack))]
    (loop [i 0 stack []]
      (if (>= i pos)
        {:stack stack}
        (let [c (.charAt s i)]
          (cond
            (= c \;) (let [e (or (str/index-of s "\n" i) (count s))]
                       (if (>= e pos) {:stack stack :in-comment? true :comment i} (recur e stack)))
            (= c \") (let [e (loop [j (inc i)]
                               (cond (>= j (count s)) nil
                                     (= \\ (.charAt s j)) (recur (+ j 2))
                                     (= \" (.charAt s j)) (inc j)
                                     :else (recur (inc j))))]
                        (if (or (nil? e) (>= e pos))
                          {:stack stack :in-string? (or (nil? e) (< pos e))
                           :escape? (and (or (nil? e) (< pos e))
                                         (odd? (count (take-while #(= \\ %) (reverse (subs s (inc i) pos))))))}
                          (recur e (add stack {:start i :end e :kind :string}))))
            (#{\( \[ \{} c) (recur (inc i) (conj stack {:open i :ch c :kids []}))
            (#{\) \] \}} c) (if (and (seq stack) (= c (closer (:ch (peek stack)))))
                              (let [f (peek stack)]
                                (recur (inc i) (add (pop stack) {:start (:open f) :end (inc i) :kind :coll})))
                              (recur (inc i) stack))
            (or (Character/isWhitespace c) (= c \,)) (recur (inc i) stack)
            :else (let [e (loop [j (if (= c \\) (+ i 2) (inc i))]
                            (if (and (< j (count s)) (not (delim? (.charAt s j)))) (recur (inc j)) j))]
                    (if (and (= c \\) (= pos (inc i)))
                      {:stack stack :escape? true}
                      (recur (min e (max pos (inc i)) (count s))
                             (if (> e pos) stack (add stack {:start i :end e :kind :atom})))))))))))


(defn- line-start-of [^String s i]
  (if-let [j (str/last-index-of s "\n" (dec i))] (if (< j i) (inc j) 0) 0))

(defn- col [s i] (- i (line-start-of s i)))

(defn- indent-of [^String line] (count (take-while #(or (= \space %) (= \tab %)) line)))

(defn- leading-closers
  [^String line]
  (vec (take-while #(#{\) \] \}} %) (drop-while #(or (= \space %) (= \tab %)) line))))

(defn- append-closers
  [^String line comment closers]
  (if (empty? closers)
    line
    (let [cut (if comment (count (str/trimr (subs line 0 comment))) (count (str/trimr line)))]
      (str (subs line 0 cut) (apply str closers) (subs line cut)))))

(defn- line-offsets [lines] (vec (reductions + 0 (map #(inc (count %)) lines))))

(defn- line-info
  [text lines offs i]
  (let [line (nth lines i)
        start (scan text (offs i))
        end (scan text (+ (offs i) (count line)))
        cmt (when (:in-comment? end) (- (:comment end) (offs i)))
        code? (not (str/blank? (subs line 0 (or cmt (count line)))))]
    {:start start :comment cmt
     :closes? (and code? (not (:in-string? start)))
     :code? (and code? (not (:in-string? end)))}))

(defn- scan-line-step
  "Advance incremental reader state {:stack :in-string?} across a single LINE
  at line-index L-IDX (no full-buffer rejoin or rescan from offset 0).
  Each stack frame stores {:open-col :ch :kids} where each kid has
  {:line :col :kind :sym?}."
  [state ^String line l-idx]
  (let [n (count line)
        add-kid (fn [stack kid]
                  (if (seq stack)
                    (update-in stack [(dec (count stack)) :kids] conj kid)
                    stack))]
    (loop [i 0
           stack (:stack state)
           in-str? (:in-string? state)
           str-start (:str-start state)
           cmt nil]
      (if (>= i n)
        (let [code? (not (str/blank? (subs line 0 (or cmt n))))]
          {:stack stack
           :in-string? in-str?
           :str-start str-start
           :comment cmt
           :code? (and code? (not in-str?))})
        (let [c (.charAt line i)]
          (if in-str?
            (cond
              (= c \\) (recur (+ i 2) stack true str-start cmt)
              (= c \") (recur (inc i)
                              (add-kid stack {:line (or (:line str-start) l-idx)
                                              :col (or (:col str-start) i)
                                              :kind :string})
                              false nil cmt)
              :else (recur (inc i) stack true str-start cmt))
            (cond
              (= c \;) (recur n stack false nil i)
              (= c \") (recur (inc i) stack true {:line l-idx :col i} cmt)
              (#{\( \[ \{} c) (recur (inc i) (conj stack {:open-col i :ch c :kids []}) false nil cmt)
              (#{\) \] \}} c)
              (if (and (seq stack) (= c (closer (:ch (peek stack)))))
                (let [f (peek stack)]
                  (recur (inc i) (add-kid (pop stack) {:line l-idx :col (:open-col f) :kind :coll}) false nil cmt))
                (recur (inc i) stack false nil cmt))
              (or (Character/isWhitespace c) (= c \,)) (recur (inc i) stack false nil cmt)
              :else
              (let [e (loop [j (if (= c \\) (+ i 2) (inc i))]
                        (if (and (< j n) (not (delim? (.charAt line j)))) (recur (inc j)) j))]
                (recur (min e n)
                       (add-kid stack {:line l-idx :col i :kind :atom :sym (subs line i (min e n))})
                       false nil
                       cmt)))))))))

(defn close
  "s with each open form closed at the end of the last line before a line
  indented at or left of its opening bracket, or at the very end. nil when a
  string is still open. Single-pass O(N) incremental scan."
  [s]
  (let [raw-lines (vec (str/split s #"\n" -1))
        nlines (count raw-lines)]
    (loop [lines raw-lines
           i 0
           st {:stack [] :in-string? false :str-start nil}
           last-code nil]
      (if (= i nlines)
        (when-not (:in-string? st)
          (let [closers (map (comp closer :ch) (rseq (:stack st)))]
            (str/join "\n" (cond-> lines
                             (and last-code (seq closers))
                             (update (:i last-code) append-closers (:comment last-code) closers)))))
        (let [line (nth lines i)
              st-end0 (scan-line-step st line i)
              cmt (:comment st-end0)
              has-code? (not (str/blank? (subs line 0 (or cmt (count line)))))
              closes? (and has-code? (not (:in-string? st)))
              shut (when (and closes? last-code (seq (:stack st)))
                     (let [k (indent-of line)
                           raw-shut (vec (drop-while #(< (:open-col %) k) (:stack st)))
                           lead (leading-closers line)]
                       (if (empty? lead)
                         (vec (rseq raw-shut))
                         (let [rstack (vec (rseq (:stack st)))
                               sc (count raw-shut)
                               lc (count lead)
                               matches? (fn [m]
                                          (and (<= (+ m lc) (count rstack))
                                               (every? (fn [idx]
                                                         (= (nth lead idx) (closer (:ch (nth rstack (+ m idx))))))
                                                       (range lc))))
                               base (max 0 (- sc lc))
                               m (or (first (filter matches? (range base -1 -1)))
                                     (first (filter matches? (range (inc base) (inc sc)))))]
                           (if m (vec (take m (rseq raw-shut))) [])))))
              nshut (count shut)
              lines' (if (pos? nshut)
                       (update lines (:i last-code) append-closers (:comment last-code) (map (comp closer :ch) shut))
                       lines)
              st-next (if (pos? nshut)
                        (let [popped (subvec (:stack st) 0 (- (count (:stack st)) nshut))]
                          (scan-line-step (assoc st :stack popped) line i))
                        st-end0)
              code? (and has-code? (not (:in-string? st-next)))
              last-code' (cond
                           code? {:i i :comment (:comment st-next)}
                           (and (pos? nshut) (:comment last-code)) (update last-code :comment + nshut)
                           :else last-code)]
          (recur lines' (inc i) st-next last-code'))))))

(def body-forms
  #{"def" "defn" "defn-" "defmacro" "defmethod" "defmulti" "defonce" "defprotocol"
    "defrecord" "deftype" "deftest" "defspec" "fn" "let" "letfn" "loop"
    "binding" "when" "when-not" "when-let" "when-some" "when-first" "if-let" "if-some"
    "if" "if-not" "do" "doseq" "dotimes" "doto" "for" "case"
    "cond" "condp" "cond->" "cond->>" "try" "catch" "finally" "ns"
    "with-open" "with-redefs" "testing" "comment" "future" "locking" "reify" "proxy"
    "extend-type" "extend-protocol" "go" "go-loop" "thread" "while" "with-out-str"})

(defn- body-form? [^String sym]
  (let [bare (if-let [i (str/last-index-of sym "/")] (subs sym (inc i)) sym)]
    (or (contains? body-forms bare) (str/starts-with? bare "def") (str/starts-with? bare "with-"))))


(defn want-indent
  "The column for the line starting at ls in s, from the forms before it:
  two in for a body form such as defn or let, under the first argument when
  it shares the head's line, else one in; one in under [ or {; 0 outside."
  [^String s ls]
  (if-let [{:keys [open ch kids]} (peek (:stack (scan s ls)))]
    (let [ocol (col s open)
          [head second] kids]
      (cond (not= ch \() (inc ocol)
            (or (nil? head) (not= :atom (:kind head))) (inc ocol)
            :else (let [sym (subs s (:start head) (:end head))]
                    (cond (body-form? sym) (+ ocol 2)
                          (str/starts-with? sym ":") (inc ocol)
                          (and second (= (line-start-of s (:start second)) (line-start-of s (:start head))))
                          (col s (:start second))
                          :else (inc ocol)))))
    0))

(defn indent
  [s]
  (want-indent (str s "\n") (inc (count s))))

(defn form-lines
  [s l]
  (let [lines (vec (str/split s #"\n" -1))
        nlines (count lines)
        open-after (loop [i 0
                          st {:stack [] :in-string? false :str-start nil}
                          acc (transient [])]
                     (if (= i nlines)
                       (persistent! acc)
                       (let [st' (scan-line-step st (nth lines i) i)]
                         (recur (inc i) st' (conj! acc (boolean (or (seq (:stack st')) (:in-string? st'))))))))
        open-after? (fn [i] (and (<= 0 i) (< i nlines) (nth open-after i)))
        from (loop [i l] (if (open-after? (dec i)) (recur (dec i)) i))
        to (loop [i l] (if (and (< i (dec nlines)) (open-after? i)) (recur (inc i)) i))]
    [from to]))

(defn- want-indent-from-stack
  [stack]
  (if-let [{:keys [open-col ch kids]} (peek stack)]
    (let [[head second] kids]
      (cond (not= ch \() (inc open-col)
            (or (nil? head) (not= :atom (:kind head))) (inc open-col)
            :else (let [sym (:sym head)]
                    (cond (body-form? sym) (+ open-col 2)
                          (str/starts-with? sym ":") (inc open-col)
                          (and second (= (:line second) (:line head))) (:col second)
                          :else (inc open-col)))))
    0))

(defn- join-closer-lines
  "O(N) single-pass closer-line joiner carrying incremental scanner state."
  [lines from to]
  (let [n (count lines)]
    (loop [i 0
           orig-i 0
           state {:stack [] :in-string? false}
           out []
           last-code nil
           dropped 0]
      (if (= i n)
        [out (- to dropped)]
        (let [line (nth lines i)
              start-in-str? (:in-string? state)
              closers (when (and (not start-in-str?) (re-matches #"\s*[\)\]\}]+\s*" line))
                        (str/trim line))]
          (if (and closers last-code (<= from (:i last-code)) (<= orig-i to))
            (let [lc-idx (:i last-code)
                  prev-line (nth out lc-idx)
                  merged (append-closers prev-line (:comment last-code) [closers])
                  out (assoc out lc-idx merged)
                  next-st (scan-line-step state closers lc-idx)
                  next-lc (cond-> last-code (:comment last-code) (update :comment + (count closers)))]
              (recur (inc i) (inc orig-i) next-st out next-lc (inc dropped)))
            (let [out-idx (count out)
                  next-st (scan-line-step state line out-idx)
                  next-lc (if (:code? next-st) {:i out-idx :comment (:comment next-st)} last-code)]
              (recur (inc i) (inc orig-i) next-st (conj out line) next-lc dropped))))))))

(defn reindent
  "s with lines from..to formatted in a single O(N) pass: each line that only
  closes forms joins the code line above it, each line starts at want-indent
  and loses trailing spaces. Lines inside a multi-line string keep their text.
  Returns the new text; line from keeps its index."
  [s from to]
  (let [lines (vec (str/split s #"\n" -1))
        [lines to] (join-closer-lines lines from (min to (dec (count lines))))
        n (count lines)]
    (loop [l 0
           state {:stack [] :in-string? false}
           out (transient [])]
      (if (= l n)
        (str/join "\n" (persistent! out))
        (let [raw-line (nth lines l)
              line (if (and (>= l from) (<= l to))
                     (let [start-in-str? (:in-string? state)
                           end-probe (scan-line-step state raw-line l)
                           end-in-str? (:in-string? end-probe)
                           trimmed (cond-> raw-line (not end-in-str?) str/trimr)]
                       (cond start-in-str? trimmed
                             (str/blank? trimmed) ""
                             :else (str (apply str (repeat (want-indent-from-stack (:stack state)) \space))
                                        (str/triml trimmed))))
                     raw-line)
              next-st (scan-line-step state line l)]
          (recur (inc l) next-st (conj! out line)))))))

(def ^:private opener-of {\) \( \] \[ \} \{})

(defn type-char
  "Typing c at cur in buf, keeping forms balanced: ( [ { and \" insert their
  pair when a space, a closer or the end follows; a closer or \" steps over
  the same character just after the cursor. Returns {:buf :cur}, or nil to
  insert c as it is: in a comment, after a backslash, or anything else."
  [^String buf cur c]
  (let [{:keys [in-string? in-comment? escape?]} (scan buf cur)
        nxt (when (< cur (count buf)) (.charAt buf cur))
        free? (or (nil? nxt) (Character/isWhitespace (char nxt)) (opener-of nxt))
        ins (fn [t] {:buf (str (subs buf 0 cur) t (subs buf cur)) :cur (inc cur)})]
    (cond
      (or in-comment? escape?) nil
      in-string? (when (and (= c \") (= nxt \")) {:buf buf :cur (inc cur)})
      (and (closer c) free?) (ins (str c (closer c)))
      (and (= c \") free?) (ins "\"\"")
      (and (opener-of c) (= nxt c)) {:buf buf :cur (inc cur)}
      :else nil)))

(defn delete-back
  "Backspace between an empty pair, () [] {} or \"\", deletes both. Returns
  {:buf :cur}, or nil for a plain Backspace."
  [^String buf cur]
  (when (and (pos? cur) (< cur (count buf)))
    (let [a (.charAt buf (dec cur)) b (.charAt buf cur)
          {:keys [in-string? in-comment? escape?]} (scan buf (dec cur))]
      (when (and (not (or in-string? in-comment? escape?))
                 (or (= b (closer a)) (= a b \")))
        {:buf (str (subs buf 0 (dec cur)) (subs buf (inc cur))) :cur (dec cur)}))))
