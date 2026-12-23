#!/usr/bin/env bb
;; Your voice data for a personal eko model, made and scored on the laptop.
;;
;;   voice.bb prompts DIR [N]          write DIR/prompts.txt: N (default 420) sentences from
;;                                     varv thread titles and jj commit subjects
;;   voice.bb record DIR               read each prompt aloud; Enter starts, Enter stops
;;   voice.bb import DIR CAPTURE [--all]
;;                                     take dictations eko kept in CAPTURE (EKO_CAPTURE_DIR),
;;                                     correcting each transcript; --all takes them unread,
;;                                     for training only
;;   voice.bb score DIR [MODEL...]     WER and speed of each model on the held-out clips,
;;                                     side by side (no MODEL: the one eko runs)
;;   voice.bb pack DIR                 DIR/voice.tar.gz to upload to Google Drive
;;
;; Every 8th clip whose text you read is held out as the test set and never
;; trained on.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str]
         '[clojure.edn :as edn] '[cheshire.core :as json])

(def home (System/getProperty "user.home"))
(def repos (concat [(str home "/guix")] (map str (fs/glob (str home "/projects") "*/.jj" {:max-depth 1}))))

(defn- speakable [s]
  (let [s (-> s (str/replace #"^\[T\d+\]\s*" "") (str/replace #"\s*\(T\d+\)" "") (str/replace #"\bT\d+('s)?\b" "")
              (str/replace #": " ", ") (str/replace #"\s+" " ") str/trim)
        s (first (str/split s #"(?<=[.;])\s"))]
    (when (and (<= 4 (count (str/split s #" ")) 22)
               (not (re-find #"[{}()<>=_\\/`*#|\[\]~$@]|--|\.(clj|zig|scm|md|edn|bb|html)\b|\d\d\d" s)))
      (str (str/replace s #"[.;,]$" "") "."))))

(defn prompts [dir n]
  (let [db (str home "/.local/share/bbh/super/super.db")
        titles (->> (str/split-lines (:out (p/sh "sqlite3" db "select data from threads")))
                    (keep #(try (:title (edn/read-string {:default (fn [_ v] v)} %)) (catch Exception _ nil))))
        subjects (mapcat (fn [r] (let [d (str (fs/parent r))]
                                   (str/split-lines (:out (p/sh {:dir (if (str/ends-with? r ".jj") d r)}
                                                                "jj" "log" "-r" "all()" "--no-graph" "-T" "description.first_line() ++ \"\n\"")))))
                         repos)
        ps (->> (concat titles subjects) (keep speakable) distinct (sort-by hash) (take n))]
    (fs/create-dirs dir)
    (spit (str dir "/prompts.txt") (str (str/join "\n" ps) "\n"))
    (println (count ps) "prompts in" (str dir "/prompts.txt") "- edit freely: fix a word, delete a line you would never say.")))

(defn- manifest [dir]
  (let [f (fs/file dir "manifest.jsonl")]
    (if (fs/exists? f) (mapv #(json/parse-string % true) (remove str/blank? (str/split-lines (slurp f)))) [])))

(defn- append! [dir row]
  (spit (str dir "/manifest.jsonl") (str (json/generate-string row) "\n") :append true))

(defn- split-of [i] (if (zero? (mod i 8)) "test" "train"))

(defn- transcribe
  "What MODEL (nil: eko's own) hears in each of WAVS, and the milliseconds it took."
  [wavs model]
  (if (empty? wavs)
    []
    (let [{:keys [exit out err]} (apply p/sh {:extra-env (if model {"EKO_MODEL" model} {})}
                                        (or (System/getenv "EKO") "eko") "transcribe" (map str wavs))
          texts (str/split (str/replace out #"\n\z" "") #"\n" -1)
          ms (map (comp parse-long second) (re-seq #"total (\d+)ms" err))]
      (when-not (and (zero? exit) (= (count wavs) (count texts) (count ms)))
        (binding [*out* *err*] (println err))
        (throw (ex-info (str "eko transcribed " (count ms) " of " (count wavs) " clips with " (or model "its own model")) {})))
      (mapv (fn [t n] {:text (str/trim t) :ms n}) texts ms))))

(defn- seconds [wav] (/ (- (fs/size wav) 44) 32000.0))

(defn record [dir]
  (let [ps (vec (str/split-lines (slurp (str dir "/prompts.txt"))))
        done (set (map :text (manifest dir)))]
    (fs/create-dirs (str dir "/wav"))
    (println "Quiet room, your usual mic, normal dictation voice. Enter starts, Enter stops; then Enter keeps it, r redoes, s skips, q quits.")
    (loop [i 0]
      (when (< i (count ps))
        (let [text (ps i)]
          (if (done text)
            (recur (inc i))
            (let [wav (str dir "/wav/" (format "%04d" i) ".wav")]
              (println (str "\n[" (inc i) "/" (count ps) "]  " text))
              (print "  Enter to start> ") (flush)
              (when (not= "q" (str/trim (or (read-line) "q")))
                (let [rec (p/process ["pw-record" "--rate" "16000" "--channels" "1" "--format" "s16" wav])]
                  (print "  recording... Enter to stop> ") (flush)
                  (read-line)
                  (Thread/sleep 250)
                  (.destroy ^Process (:proc rec)) @rec
                  (let [heard (:text (first (transcribe [wav] nil)))]
                    (println "  eko heard:" heard)
                    (print "  keep? [Enter/r/s/q] ") (flush)
                    (case (str/trim (or (read-line) "q"))
                      "r" (recur i)
                      "s" (recur (inc i))
                      "q" nil
                      (do (append! dir {:audio_filepath (str "wav/" (fs/file-name wav))
                                        :duration (seconds wav) :text text
                                        :split (split-of i) :eko_base heard})
                          (recur (inc i))))))))))))
    (let [m (manifest dir)]
      (println (format "\n%d clips, %.1f min (%d test)." (count m) (/ (reduce + (map :duration m)) 60) (count (filter #(= "test" (:split %)) m)))))))

(defn- words [s] (->> (str/split (str/lower-case s) #"[^a-z0-9'+.-]+") (map #(str/replace % #"^[.'-]+|[.'-]+$" "")) (remove str/blank?) vec))

(defn- edit-ops
  "Word-level edit distance and the reference words that were missed."
  [ref hyp]
  (let [r (words ref) h (words hyp) n (count r) m (count h)
        d (reduce (fn [d [i j]] (assoc-in d [i j] (cond (zero? i) j (zero? j) i
                                                     :else (min (inc (get-in d [(dec i) j])) (inc (get-in d [i (dec j)]))
                                                                (+ (get-in d [(dec i) (dec j)]) (if (= (r (dec i)) (h (dec j))) 0 1))))))
                  (vec (repeat (inc n) (vec (repeat (inc m) 0))))
                  (for [i (range (inc n)) j (range (inc m))] [i j]))]
    {:errors (get-in d [n m]) :words n :missed (remove (set h) r)}))

;; Under half a second is a slip of the key; over 40 s is more than the
;; notebook trains on.
(defn- usable? [{:keys [duration text]}] (and (<= 0.5 duration 40) (not (str/blank? text))))

(defn import-captures [dir capture all?]
  (let [skip-file (str dir "/skipped.txt")
        seen (into (set (map :source (manifest dir)))
                   (when (fs/exists? skip-file) (str/split-lines (slurp skip-file))))
        source #(str capture "/" (:audio_filepath %))
        rows (manifest capture)
        fresh (filterv #(and (usable? %) (not (seen (source %)))) rows)
        take! (fn [row text split]
                (let [wav (str "wav/capture-" (fs/file-name (:audio_filepath row)))]
                  (fs/copy (source row) (str dir "/" wav) {:replace-existing true})
                  (append! dir {:audio_filepath wav :duration (:duration row) :text text :split split
                                :eko_base (:text row) :source (source row)})))]
    (when (empty? rows) (throw (ex-info (str "no manifest.jsonl with dictations in " capture) {})))
    (fs/create-dirs (str dir "/wav"))
    (if all?
      ;; An unread transcript is eko's own guess: held out, it would score eko
      ;; against itself.
      (run! #(take! % (:text %) "train") fresh)
      (do
        (println "What did you say? Enter: as shown; p plays it; s skips; q quits; anything else is the right text.")
        (loop [i 0 n (count (filter :source (manifest dir)))]
          (when-let [row (get fresh i)]
            (println (format "\n[%d/%d, %.1fs]  %s" (inc i) (count fresh) (double (:duration row)) (:text row)))
            (print "  > ") (flush)
            (let [a (some-> (read-line) str/trim)]
              (case (or a "q")
                "q" nil
                "p" (do (p/sh "pw-play" (source row)) (recur i n))
                "s" (do (spit skip-file (str (source row) "\n") :append true) (recur (inc i) n))
                (do (take! row (if (= "" a) (:text row) a) (split-of n)) (recur (inc i) (inc n)))))))))
    (let [m (filter :source (manifest dir))]
      (println (format "\n%d of %d dictations imported (%d test); %d too short, too long or empty."
                       (count m) (count rows) (count (filter #(= "test" (:split %)) m)) (count (remove usable? rows)))))))

(defn- round1 [x] (/ (Math/round (* 10.0 x)) 10.0))

(defn- score-model [dir clips model]
  (let [heard (transcribe (map #(str dir "/" (:audio_filepath %)) clips) model)
        rs (mapv (fn [{:keys [text]} h] (merge (edit-ops text (:text h)) h)) clips heard)
        errs (reduce + (map :errors rs)) n (reduce + (map :words rs))]
    {:model (or model "eko default") :clips (count rs) :words n :errors errs
     :wer (when (pos? n) (round1 (* 100.0 (/ errs n))))
     :sentences-exact (count (filter (comp zero? :errors) rs))
     :median-ms (nth (sort (map :ms rs)) (quot (count rs) 2))
     :most-missed (vec (take 15 (sort-by (juxt (comp - val) key) (frequencies (mapcat :missed rs)))))
     :heard (mapv :text heard)}))

(defn score [dir models]
  (let [clips (filterv #(= "test" (:split %)) (manifest dir))
        _ (when (empty? clips) (throw (ex-info (str "no held-out clips in " dir) {})))
        results (mapv #(score-model dir clips %) models)
        short (mapv #(str (fs/file-name (:model %))) results)
        names (if (apply distinct? short) short (mapv :model results))]
    (doseq [r results]
      ;; By the whole path: models in two directories may share a file name.
      (spit (str dir "/score" (str/replace (str "/" (:model r)) #"/+" "-") ".edn") (pr-str (dissoc r :heard))))
    (println (format "%d held-out clips, %d words" (count clips) (:words (first results))))
    (println "   WER  exact  median  model")
    (doseq [[r n] (map vector results names)]
      (println (format "%5.1f%%  %5d  %4dms  %s" (:wer r) (:sentences-exact r) (:median-ms r) n)))
    (if (= 1 (count results))
      (println "most missed:" (str/join ", " (map (fn [[w c]] (str w " x" c)) (:most-missed (first results)))))
      (doseq [[i {:keys [text]}] (map-indexed vector clips)
              :let [heard (mapv #(get-in % [:heard i]) results)]
              :when (apply not= (map words heard))]
        (println (str "\nsaid: " text))
        (doseq [[n h] (map vector names heard)] (println (str "  " n ": " h)))))))

(def tools (str (fs/parent (fs/absolutize *file*))))

(defn pack [dir]
  ;; The notebook's scripts travel with the clips, so it runs the very files
  ;; tested here.
  (p/shell {:dir dir} "tar" "czf" "voice.tar.gz" "manifest.jsonl" "wav"
           "-C" tools "gguf_patch.py" "gguf_prune_pack.py" "train.py"
           "nemo-constraints.txt")
  (println "Upload" (str dir "/voice.tar.gz") "to My Drive/eko-voice/ (drive.google.com, New, File upload)."))

(let [[cmd dir & args] *command-line-args*
      abs #(str (fs/absolutize %))
      dir (some-> dir abs)
      usage #(do (println "usage: voice.bb prompts|record|import|score|pack DIR [N | CAPTURE [--all] | MODEL...]") (System/exit 2))]
  (if-not dir
    (usage)
    (try
      (case cmd
        "prompts" (prompts dir (or (some-> (first args) parse-long) 420))
        "record" (record dir)
        "import" (if-let [c (first (remove #{"--all"} args))]
                   (import-captures dir (abs c) (boolean (some #{"--all"} args)))
                   (usage))
        "score" (score dir (or (seq (map abs args)) [nil]))
        "pack" (pack dir)
        (usage))
      (catch clojure.lang.ExceptionInfo e
        (binding [*out* *err*] (println "voice.bb:" (ex-message e)))
        (System/exit 1)))))
