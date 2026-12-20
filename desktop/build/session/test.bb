(require '[babashka.fs :as fs]
         '[clojure.test.check :as tc]
         '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])
(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(load-file (str root "/desktop/lib/session.clj"))

;; A runtime dir holds wayland-N sockets (some with .lock files); an arbitrary
;; subset belongs to the login segel. Files get distinct, shuffled mtimes.
(def gen-dir
  (gen/let [ns (gen/set (gen/choose 0 30) {:min-elements 1 :max-elements 8})
            order (gen/shuffle (vec ns))
            login (gen/vector gen/boolean (count ns))]
    {:order order :login (set (for [[n l] (map vector order login) :when l] (str "wayland-" n)))}))

(defn build! [{:keys [order]}]
  (let [dir (fs/create-temp-dir)]
    (doseq [[i n] (map-indexed vector order)]
      (let [f (fs/path dir (str "wayland-" n))]
        (spit (str f) "")
        (spit (str f ".lock") "")
        (fs/set-last-modified-time f (java.nio.file.attribute.FileTime/from (java.time.Instant/ofEpochSecond (+ 1000000 (* 10 i)))))))
    dir))

(def prop-picks
  (prop/for-all [{:keys [order login] :as d} gen-dir]
    (let [dir (build! d)
          pick (session/pick-display dir login)
          names (map #(str "wayland-" %) order)   ; oldest first
          expect (last (or (seq (filter login names)) names))]
      (fs/delete-tree dir)
      (= expect pick))))

(let [r (tc/quick-check 200 prop-picks :seed (or (some-> (System/getenv "SEED") parse-long) 1))]
  (println (if (:pass? r) "ok   a login segel's display beats a newer test segel's; with none, the newest wins" (str "FAIL " (pr-str r))))
  (System/exit (if (:pass? r) 0 1)))
