(ns malm.hole-test
  "Property-based and real-library integration verification for `malm.hole` and `malm-hole`."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [malm.core :as m]
            [malm.hole :as hole]
            [malm.interp :as interp]
            [malm.props :as props]))

(def ^:private repo-root
  (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." ".." ".."))))

(def ^:private lib-alg (str repo-root "/projects/malm/lib/alg"))

(def planted-lib-cases
  "Seven real `^:total` functions under `projects/malm/lib/alg/` with planted typed holes."
  [{:name "ring-grid-phys"
    :file (str lib-alg "/ring_grid.malm")
    :fn "ring-grid-phys"
    :replace "(+ head y)"
    :hole "(hole :usize :hole/phys-offset)"
    :args [{:head 3 :rows 10} 4]
    :want-type :usize
    :want-gamma {"g" :RingGrid "y" :usize "rows" :usize "head" :usize "rem-to-end" :usize}
    :want-sigma {"g" {:head 3 :rows 10} "y" 4 "rows" 10 "head" 3 "rem-to-end" 7}
    :want-ensures ["valid"]
    :fill "(+ head y)"
    :want-fill-val 7}
   {:name "clip-row-range"
    :file (str lib-alg "/dirty_clip.malm")
    :fn "clip-row-range"
    :replace "(RowSpan s e)"
    :hole "(hole RowSpan :hole/clipped-span)"
    :args [40 100 20 140 240]
    :want-type :RowSpan
    :want-gamma {"rows" :usize "origin-y" :i32 "cell-h" :i32 "clip-y0" :i32 "clip-y1" :i32 "s" :usize "e" :usize}
    :want-sigma {"rows" 40 "origin-y" 100 "cell-h" 20 "clip-y0" 140 "clip-y1" 240 "s" 2 "e" 7}
    :want-ensures ["ordered" "bounded"]
    :fill "(RowSpan s e)"
    :want-fill-val {"f_start" 2 "f_end" 7}}
   {:name "mix-chan"
    :file (str lib-alg "/diff_core.malm")
    :fn "mix-chan"
    :replace "(if (> res 255u32) 255u8 (as u8 res))"
    :hole "(hole :u8 :hole/clamped-u8)"
    :args [200 100 50]
    :want-type :u8
    :want-gamma {"fg" :u8 "bg" :u8 "pct" :u8 "p" :u32 "inv" :u32 "num" :u32 "res" :u32}
    :want-sigma {"fg" 200 "bg" 100 "pct" 50 "p" 50 "inv" 50 "num" 15050 "res" 150}
    :want-ensures []
    :fill "(if (> res 255u32) 255u8 (as u8 res))"
    :want-fill-val 150}
   {:name "intraline-bounds"
    :file (str lib-alg "/diff_core.malm")
    :fn "intraline-bounds"
    :replace "(IntralineBounds pre (- na suf) pre (- nb suf))"
    :hole "(hole IntralineBounds :hole/trim-result)"
    :args ["abcXYZdef" "abcWdef"]
    :want-type :IntralineBounds
    :want-gamma {"a" [:slice :u8] "b" [:slice :u8] "na" :usize "nb" :usize "min-n" :usize
                 "pre" :usize "rem-a" :usize "rem-b" :usize "max-suf" :usize "suf" :usize}
    :want-sigma {"na" 9 "nb" 7 "min-n" 7 "pre" 3 "rem-a" 6 "rem-b" 4 "max-suf" 4 "suf" 3}
    :want-ensures ["a-in-bounds" "b-in-bounds"]
    :fill "(IntralineBounds pre (- na suf) pre (- nb suf))"
    :want-fill-val {"f_a_lo" 3 "f_a_hi" 6 "f_b_lo" 3 "f_b_hi" 4}}
   {:name "sift-down-step"
    :file (str lib-alg "/top_k.malm")
    :fn "sift-down-step"
    :replace "(if (and (< r n) (top-k-worse (aget heap r) (aget heap best1)))"
    :hole "(if (hole :bool :hole/right-child-worse)"
    :args [[{:score 10 :idx 0} {:score 5 :idx 1} {:score 2 :idx 2}] 0 3]
    :want-type :bool
    :want-gamma {"heap" [:slice :TopKItem] "i" :usize "n" :usize "l" :usize "r" :usize "best1" :usize}
    :want-sigma {"i" 0 "n" 3 "l" 1 "r" 2 "best1" 1}
    :want-ensures ["in-bounds" "monotone"]
    :fill "(and (< r n) (top-k-worse (aget heap r) (aget heap best1)))"
    :want-fill-val 2}
   {:name "fenwick-prefix-sum"
    :file (str lib-alg "/fenwick.malm")
    :fn "fenwick-prefix-sum"
    :replace "(+% acc (aget tree i))"
    :hole "(hole :u64 :hole/fenwick-acc)"
    :args [[0 3 5 2 12] 3]
    :want-type :u64
    :want-gamma {"tree" [:slice :u64] "idx" :usize "n" :usize "start" :usize "i" :usize "acc" :u64 "step" :usize}
    :want-sigma {"idx" 3 "n" 5 "start" 3 "i" 3 "acc" 0 "step" 1}
    :want-ensures []
    :fill "(+% acc (aget tree i))"
    :want-fill-val 7}
   {:name "i64-to-sortable-u64"
    :file (str lib-alg "/radix_core.malm")
    :fn "i64-to-sortable-u64"
    :replace "(- (- SIGN-BIT-U64 1u64) (as u64 (- -1i64 x)))"
    :hole "(hole :u64 :hole/neg-sortable)"
    :args [-5]
    :want-type :u64
    :want-gamma {"x" :i64}
    :want-sigma {"x" -5}
    :want-ensures ["order-sign"]
    :fill "(- (- SIGN-BIT-U64 1u64) (as u64 (- -1i64 x)))"
    :want-fill-val 9223372036854775803}])

(defn- check-planted-lib-cases []
  (let [fails (atom [])]
    (doseq [{:keys [name file replace hole args want-type want-gamma want-sigma want-ensures fill want-fill-val]
             fn-name :fn} planted-lib-cases]
      (let [orig (slurp file)
            planted (str/replace-first orig replace hole)
            res (hole/inspect-source planted {:file file :dir lib-alg :fn-name fn-name :args args :fill fill})
            h (first (:holes res))]
        (when-not (and (:ok res)
                       (= want-type (:expected-type h))
                       (:reached? h)
                       (= want-gamma (:gamma h))
                       (every? (fn [[k v]] (= v (get (:sigma h) k))) want-sigma)
                       (= (set want-ensures) (set (map :name (:ensures res))))
                       (get-in res [:fill-check :ok])
                       (= want-fill-val (get-in res [:fill-check :value])))
          (swap! fails conj {:case name :res res}))))
    (if (empty? @fails)
      (do (println "ok   malm.hole real-lib integration:" (count planted-lib-cases) "/" (count planted-lib-cases))
          true)
      (do (println "FAIL malm.hole real-lib integration:" (pr-str @fails))
          false))))

(defn- check-dual-branch-property []
  (let [src (-> (slurp (str lib-alg "/ring_grid.malm"))
                (str/replace "(+ head y)" "(hole :usize :hole/no-wrap)")
                (str/replace "(- y rem-to-end)" "(hole :usize :hole/wrap)"))
        oracle-chk (m/checked-library (slurp (str lib-alg "/ring_grid.malm")) lib-alg)
        gen-input (gen/bind (gen/choose 1 128)
                            (fn [rows]
                              (gen/tuple (gen/return rows)
                                         (gen/choose 0 (dec rows))
                                         (gen/choose 0 (dec rows)))))]
    (props/check
      "malm.hole/ring-grid-dual-branch-closure"
      60
      (prop/for-all [[rows head y] gen-input]
        (let [res (hole/inspect-source src {:file "ring_grid.malm" :dir lib-alg
                                            :fn-name "ring-grid-phys"
                                            :args [{:head head :rows rows} y]})
              by-id (into {} (map (juxt :id identity) (:holes res)))
              no-wrap? (< y (- rows head))
              reached (if no-wrap? (:hole/no-wrap by-id) (:hole/wrap by-id))
              unreached (if no-wrap? (:hole/wrap by-id) (:hole/no-wrap by-id))
              sigma (:sigma reached)
              oracle (:value (interp/call-fn oracle-chk "ring-grid-phys" [{"f_head" head "f_rows" rows} y]))
              expected-val (if no-wrap? (+ head y) (- y (- rows head)))]
          (props/reached! :branch-no-wrap no-wrap?)
          (props/reached! :branch-wrap (not no-wrap?))
          (and (:ok res)
               (:reached? reached)
               (not (:reached? unreached))
               (= :usize (:expected-type reached) (:expected-type unreached))
               (= rows (get sigma "rows"))
               (= head (get sigma "head"))
               (= (- rows head) (get sigma "rem-to-end"))
               (= y (get sigma "y"))
               (= oracle expected-val))))
      :reach #{:branch-no-wrap :branch-wrap})))

(defn- check-safety-boundaries []
  (let [ring-src (slurp (str lib-alg "/ring_grid.malm"))
        bad-type (hole/inspect-source (str/replace ring-src "(+ head y)" "(hole :bool :hole/bad)")
                                      {:file "ring_grid.malm" :dir lib-alg :fn-name "ring-grid-phys"
                                       :args [{:head 1 :rows 4} 1]})
        bad-pre  (hole/inspect-source (str/replace ring-src "(+ head y)" "(hole :usize :hole/ok)")
                                      {:file "ring_grid.malm" :dir lib-alg :fn-name "ring-grid-phys"
                                       :args [{:head 1 :rows 4} 9]})
        non-tot  (hole/inspect-source "(defn ^usize f [^usize x] (hole :usize :hole/x))"
                                      {:file "non-total.malm" :dir lib-alg :fn-name "f" :args [1]})
        ;; Real CLI boundary round-trip via desktop/bin/malm-hole --edn
        tmp (str (fs/create-temp-dir {:prefix "malm-hole-cli-"}))
        cli-ok
        (try
          (let [f (str tmp "/ring.malm")
                _ (spit f (str/replace ring-src "(+ head y)" "(hole :usize :hole/cli)"))
                r (p/shell {:out :string :err :string :continue true}
                           (str repo-root "/desktop/bin/malm-hole")
                           f "--fn" "ring-grid-phys" "--args" "[{:head 2 :rows 8} 3]" "--edn")
                parsed (when (zero? (:exit r)) (edn/read-string (:out r)))]
            (and (zero? (:exit r))
                 (:ok parsed)
                 (= :hole/cli (get-in parsed [:holes 0 :id]))
                 (= 6 (get-in parsed [:holes 0 :sigma "rem-to-end"]))))
          (finally (fs/delete-tree tmp)))
        ok? (and (false? (:ok bad-type)) (= :type-error (:error bad-type))
                 (false? (:ok bad-pre)) (= :precondition (:error bad-pre))
                 (false? (:ok non-tot)) (= :not-total (:error non-tot))
                 cli-ok)]
    (println (if ok? "ok   malm.hole safety boundaries + CLI EDN" "FAIL malm.hole safety boundaries")
             {:bad-type (:error bad-type) :bad-pre (:error bad-pre) :non-tot (:error non-tot) :cli-ok cli-ok})
    ok?))

(defn -main [& _]
  (every? true?
          [(check-planted-lib-cases)
           (check-dual-branch-property)
           (check-safety-boundaries)]))

(when (= (System/getProperty "babashka.file") *file*)
  (System/exit (if (-main) 0 1)))
