(require '[clojure.edn :as edn]
         '[clojure.string :as str])

(defn view
  "A value reached from X without copying, or a heap collection that shares X's
  nodes. Total: any kind applies to any value."
  [kind i x]
  (cond
    (and (= kind :child) (coll? x) (seq x)) (nth (seq x) (mod i (count x)))
    (and (= kind :seq) (coll? x)) (seq x)
    (and (= kind :rest) (coll? x)) (rest x)
    (and (= kind :subvec) (vector? x)) (subvec x (mod i (inc (count x))))
    (and (= kind :grow) (vector? x)) (conj x i)
    (and (= kind :grow) (map? x)) (assoc x ::grown i)
    (and (= kind :subs) (string? x)) (subs x (mod i (inc (count x))))
    :else x))

(defn open! [dir id kind v]
  (let [path (str dir "/" id ".fbbflat")]
    (case kind
      :file (do (snabb.flat/write path v) (snabb.flat/read path))
      :memfd (let [fd (snabb.flat/memfd v)
                   w (snabb.flat/read-fd fd)]
               (snabb.impl/fd-close* fd)
               w)
      :framed (let [out (snabb.impl/fd-open* path 1)
                    _ (snabb.flat/write-fd out v)
                    _ (snabb.impl/fd-close* out)
                    in (snabb.impl/fd-open* path 0)
                    w (snabb.flat/read-fd in)]
                (snabb.impl/fd-close* in)
                w))))

(defn mapped-count
  "How many flat files and memfds the kernel says are still mapped. Framed
  values are read into anonymous memory, so they have no name to count."
  []
  (count (filter #(str/includes? % "fbbflat") (str/split-lines (slurp "/proc/self/maps")))))

(defn churn [n]
  (dotimes [i n] (vec (range i (+ i 2000)))))

(defn check!
  "Every held value still reads as its twin, which never touched a mapping.
  Printing is most of the test's cost, so only values whose region was unmapped
  are printed, after the commands that can take it away."
  [{:keys [slots unmapped]} step op]
  (doseq [[slot {:keys [twin twin-str held region]}] slots]
    (when-not (and (= twin held) (= (hash twin) (hash held)) (or (not (#{:unmap :churn} op)) (not (unmapped region)) (= @twin-str (pr-str held))))
      (println "BAD" (pr-str {:step step :slot slot :want twin :got held}))
      (System/exit 1))))

(defn step
  "Runs one command: the new state, and what it reached."
  [dir {:keys [slots unmapped] :as st} [op slot a b c]]
  (case op
    :open (let [v [b]
                id (:next st)]
            (-> (assoc-in st [:slots slot] {:twin v :twin-str (delay (pr-str v)) :held (open! dir id a v) :region id :root true})
                (update :next inc)
                (update :named + (if (= a :framed) 0 1))))
    :view (if-let [s (slots slot)]
            (assoc-in st [:slots c] (let [twin (view a b (:twin s))] {:twin twin :twin-str (delay (pr-str twin)) :held (view a b (:held s)) :region (:region s)}))
            st)
    :drop (update st :slots dissoc slot)
    :unmap (if-let [{:keys [held region root]} (slots slot)]
             (let [did (snabb.flat/unmap! held)
                   fresh (not (unmapped region))]
               (when (or (and did (not fresh)) (and root (not= did fresh)))
                 (println "BAD unmap!" (pr-str {:slot slot :root root :returned did :already-unmapped (not fresh)}))
                 (System/exit 1))
               (cond-> st
                 did (update :unmapped conj region)
                 (not fresh) (update :reached conj :unmap-twice)
                 (and did (not root)) (update :reached conj :unmap-through-view)))
             st)
    :churn (let [_ (churn slot)
                 released (< (mapped-count) (:named st))
                 held (filter #(and (unmapped (:region %)) (coll? (:held %)) (seq (:held %))) (vals slots))]
             (cond-> st
               released (update :reached conj :released)
               (some :root held) (update :reached conj :held-across-unmap)
               (some (complement :root) held) (update :reached conj :view-across-unmap)
               (and released (seq held)) (update :reached conj :released-beside-held)))))

(defn run-commands [dir cmds]
  (loop [st {:slots {} :unmapped #{} :next 0 :named 0 :reached #{}} [cmd & more] cmds i 0]
    (if-not cmd
      (println "OK" (pr-str (:reached st)))
      (let [st (step dir st cmd)]
        (check! st i (first cmd))
        (recur st more (inc i))))))

(defn run-loop
  "Reads and unmaps N small values and prints the most mappings held at once."
  [n]
  (println (reduce (fn [most i]
                     (let [w (open! nil i :memfd [i])]
                       (when-not (and (= [i] w) (snabb.flat/unmap! w)) (System/exit 1))
                       (if (zero? (mod i 256)) (max most (mapped-count)) most)))
                   0 (range n))))

(let [[mode a b] *command-line-args*]
  (case mode
    "commands" (run-commands a (edn/read-string (slurp b)))
    "loop" (run-loop (parse-long a))))
