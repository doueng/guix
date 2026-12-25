#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.string :as str]
         '[clojure.test.check :as tc]
         '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])

(def root (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) "../../.."))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[imgview :as iv])

(def tmp (str (fs/real-path (fs/create-temp-dir {:prefix "imgview-test-"}))))
(def seed (or (some-> (System/getenv "PROP_SEED") parse-long) (System/currentTimeMillis)))
(def failures (atom 0))

(defn property! [what cases labels p]
  (let [reached (atom #{})
        r (tc/quick-check cases (p #(swap! reached conj %)) :seed seed)
        missed (remove @reached labels)]
    (println (if (and (:pass? r) (empty? missed)) "ok  " "FAIL") what)
    (when-not (:pass? r) (prn (:seed r) (:smallest (:shrunk r))))
    (when (seq missed) (println "  PROP_SEED" seed "never reached" missed))
    (when (or (not (:pass? r)) (seq missed)) (swap! failures inc))))

(def image-names ["a.png" "B.PNG" "c.jpeg" "d.JPG" "e.webp" "F.WebP" "10.png" "2.png" "två bilder.png" "dots.in.name.jpg" "q'uo\"te.png"])
(def other-names ["notes.txt" "noext" "png" "x.png.bak" "y.gif" "z.svg" ".hidden.png" ".png"])

(def gen-entry
  (gen/tuple (gen/frequency [[3 (gen/elements image-names)] [2 (gen/elements other-names)]])
             (gen/frequency [[8 (gen/return :file)] [1 (gen/return :dir)] [1 (gen/return :dangling)]
                             [1 (gen/return :locked)] [1 (gen/return :pipe)]])))

(def gen-visit
  (gen/let [entries (gen/fmap #(into {} %) (gen/vector gen-entry 0 12))
            asked (gen/frequency [[2 (gen/vector (gen/elements (or (seq (for [[n kind] entries :when (= :file kind)] n)) ["gone.png"])) 2 4)]
                                  [4 (gen/vector (gen/elements (or (seq (keys entries)) ["gone.png"])) 1)]
                                  [2 (gen/vector (gen/elements (concat image-names other-names)) 1 4)]
                                  [2 (gen/return ["."])]])
            siblings? gen/boolean
            absolute? gen/boolean]
    {:entries entries :asked asked :siblings? siblings? :absolute? absolute?}))

(def pipe (str tmp "/pipe"))
(p/check (p/sh "mkfifo" pipe))

(defn visit-dir! [entries]
  (let [dir (str tmp "/pics")]
    (fs/delete-tree dir)
    (fs/create-dirs dir)
    (doseq [[n kind] entries]
      (case kind
        :file (spit (str dir "/" n) "")
        :dir (fs/create-dir (str dir "/" n))
        :dangling (fs/create-sym-link (str dir "/" n) (str tmp "/nowhere"))
        :locked (do (spit (str dir "/" n) "") (fs/set-posix-file-permissions (str dir "/" n) "---------"))
        :pipe (fs/create-link (str dir "/" n) pipe)))
    dir))

(property!
 "the image asked for opens first, among exactly the images its folder shows" 300
 [:missing :unreadable :no-file :folder :empty-folder :lone :siblings :odd-name :several]
 (fn [reach!]
   (prop/for-all [{:keys [entries asked siblings? absolute?]} gen-visit]
     (let [dir (visit-dir! entries)
           full #(if (= "." %) dir (str dir "/" %))
           {:keys [paths index error]} (iv/resolve-images {:paths (if absolute? (mapv full asked) asked) :siblings? siblings?} dir)
           here (set (for [[n kind] entries :when (and (#{:file :locked} kind) (some #{n} image-names))] (full n)))
           refusal #(when-not (= "." %)
                      (case (entries %)
                        (:file :dir) nil
                        :locked [:unreadable "not readable"]
                        :pipe [:no-file "not a regular file"]
                        [:missing "no such file"]))
           refused (first (filter refusal asked))
           [one & more] asked]
       (cond
         refused
         (let [[label why] (refusal refused)]
           (reach! label)
           (and (nil? paths) (= error (str (full refused) ": " why))))

         (some #(or (= "." %) (= :dir (entries %))) asked)
         (if (= ["."] asked)
           (if (seq here)
             (do (reach! :folder) (and (= here (set paths)) (= (count here) (count paths)) (= 0 index)))
             (do (reach! :empty-folder) (and (nil? paths) (str/includes? error dir))))
           (or (some? error) (every? #(not (fs/directory? %)) paths)))

         more
         (do (reach! :several) (and (= (mapv full asked) paths) (= 0 index)))

         siblings?
         (do (reach! :siblings)
             (when-not (some #{one} image-names) (reach! :odd-name))
             (and (= (full one) (nth paths index))
                  (= (conj here (full one)) (set paths))
                  (apply distinct? paths)
                  (= (map str/lower-case paths) (sort (map str/lower-case paths)))))

         :else
         (do (reach! :lone) (and (= [(full one)] paths) (= 0 index))))))))

(def gen-word (gen/frequency [[3 (gen/elements ["a.png" "-" "dir/b c.jpg" "--title" "--wait" "-x.png" "--"])]
                              [1 (gen/fmap #(str "p" %) gen/string-alphanumeric)]]))
(def gen-line
  (gen/let [paths (gen/vector gen-word 0 5)
            wait? gen/boolean
            alone? gen/boolean
            title (gen/one-of [(gen/return nil) gen-word gen/string])
            before (gen/choose 0 5)
            order gen/nat]
    {:paths paths :wait? wait? :siblings? (not alone?) :title title :before before :order order}))

(defn- dashed? [p] (and (str/starts-with? p "-") (not= p "-")))

(property!
 "every flag and path given is read back, in any order" 500
 [:nothing :dash-path :title :mixed]
 (fn [reach!]
   (prop/for-all [{:keys [paths wait? siblings? title before order]} gen-line]
     (let [[early late] (split-at (min before (count (take-while (complement dashed?) paths))) paths)
           flags (cond-> [] wait? (conj ["--wait"]) (not siblings?) (conj ["--no-siblings"]) title (conj ["--title" title]))
           flags (when (seq flags) (take (count flags) (drop (mod order (count flags)) (cycle flags))))
           args (concat (first flags) early (mapcat identity (rest flags)) (when (or (some dashed? late) (odd? order)) ["--"]) late)
           got (iv/parse-args args)]
       (when (some dashed? late) (reach! :dash-path))
       (when title (reach! :title))
       (when (and (seq early) (seq late) (seq flags)) (reach! :mixed))
       (if (empty? paths)
         (do (reach! :nothing) (string? (:error got)))
         (= (cond-> {:paths paths :wait? wait? :siblings? siblings?} title (assoc :title title)) got))))))

(property!
 "an unknown option, or a title or path left out, is refused" 200
 [:unknown :no-title :empty-path]
 (fn [reach!]
   (prop/for-all [ok (gen/vector (gen/elements ["a.png" "--wait" "--no-siblings"]) 0 4)
                  bad (gen/one-of [(gen/fmap #(vector :unknown (str "--z" %)) gen/string-alphanumeric)
                                   (gen/return [:no-title "--title"])
                                   (gen/return [:empty-path ""])])]
     (reach! (first bad))
     (string? (:error (iv/parse-args (conj ok (second bad))))))))

(def gen-images
  (gen/let [n (gen/one-of [(gen/choose 1 8) (gen/choose 100 1500)])
            name-size (gen/elements [1 20 250])
            letter (gen/elements ["a" "å" "\"" "画"])
            index (gen/choose 0 (dec n))
            limit (gen/elements [0 100 5000 iv/request-bytes])]
    [{:paths (mapv #(str "/" (str/join (repeat name-size letter)) % ".png") (range n)) :index index} limit]))

(defn- bytes-of [s] (alength (.getBytes ^String s "UTF-8")))

(property!
 "a folder too big for one request is cut around the image asked for" 150
 [:whole :cut-both :cut-one]
 (fn [reach!]
   (prop/for-all [[{:keys [paths index] :as images} limit] gen-images]
     (let [{sent :paths at :index :as cut} (iv/fit-request images limit)
           lo (- index at)
           hi (+ lo (count sent))
           size #(reduce + (map (comp inc bytes-of pr-str) %))
           left (- limit (size sent))
           form (pr-str (iv/request cut {:wait? true :title (str/join (repeat 200 "ä"))}))]
       (reach! (case (+ (if (pos? lo) 1 0) (if (< hi (count paths)) 1 0)) 0 :whole 1 :cut-one 2 :cut-both))
       (and (= sent (subvec paths lo hi))
            (= (nth paths index) (nth sent at))
            (or (= 1 (count sent)) (<= (size sent) limit))
            (or (zero? lo) (> (size [(nth paths (dec lo))]) left))
            (or (= hi (count paths)) (> (size [(nth paths hi)]) left))
            (< (bytes-of form) 65536)
            (= sent (get-in (edn/read-string form) [1 :args :paths])))))))

(fs/delete-tree tmp)
(println (if (zero? @failures) "imgview: all passed" (str "imgview: " @failures " failed")))
(System/exit (min 1 @failures))
