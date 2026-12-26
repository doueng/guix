;; A paste into Tern on Kaj's native surface arrives verbatim, as one edit.
;; snabb test/paste_e2e.clj TERN          the property; PASTE_SEED and PASTE_TRIALS set the run
;; snabb test/paste_e2e.clj TERN --bench  how long pastes of three sizes take
(ns paste-e2e
  (:require [babashka.classpath :as cp]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(def root (str (fs/parent (fs/parent (fs/absolutize *file*)))))
(cp/add-classpath (or (System/getenv "KAJDRIVE") (str (fs/path (fs/parent root) "kaj" "drive"))))
(require '[kajdrive :as kd])

(def tern (str (fs/absolutize (or (first *command-line-args*) (str root "/rel/tern")))))
(defn env-long [k d] (or (some-> (System/getenv k) parse-long) d))
(def seed (env-long "PASTE_SEED" (System/currentTimeMillis)))
(def trials (env-long "PASTE_TRIALS" 16))
;; One `kaj ctl` request holds 8 KB of base64.
(def max-chars 1200)

(defn b64 [^String s] (.encodeToString (java.util.Base64/getEncoder) (.getBytes s "UTF-8")))

(defn start! [d]
  (kd/start! {:cmd [tern] :cwd d :size [100 30] :native? true
              :env {"HOME" (str d "/home") "XDG_CONFIG_HOME" (str d "/cfg")
                    "TERN_LEADER" "/dev/null" "TERM" "xterm-256color"}}))

(defn steps! [k steps]
  (doseq [s steps]
    (when-let [f (kd/step! k nil nil s)]
      (throw (ex-info (:fail f) (assoc f :at s))))))

(defn cmd [c] [[:type (str ":" c "\r")]])

(defn paste! [k text] (kd/ctl-json k "paste" (:pane k) (b64 text)))

(defn gen-text
  "Text whose characters are Vim commands, newlines of both kinds, tabs and
  multi-byte characters; the mix and the length differ per call."
  [^java.util.Random r]
  (let [pieces ["d" "d" "u" "i" "o" "x" "G" "q" ":" "/" "." "5" " " "(" "\"" "\t" "\n" "\r\n" "å" "λ" "😀"]
        some-of (vec (repeatedly (inc (.nextInt r (count pieces))) #(nth pieces (.nextInt r (count pieces)))))
        n (inc (.nextInt r (nth [4 80 max-chars] (.nextInt r 3))))]
    (apply str (repeatedly n #(nth some-of (.nextInt r (count some-of)))))))

(def before "one\ntwo\n")

(defn expected
  "What BEFORE becomes when TEXT is pasted at its start in MODE: normal mode
  puts it as p does, after the first character, or after the line when it
  ends in a newline."
  [mode text]
  (let [t (str/replace text "\r\n" "\n")]
    (cond (= mode :insert) (str t before)
          (str/ends-with? t "\n") (str "one\n" t "two\n")
          :else (str "o" t "ne\ntwo\n"))))

(defn trial! [k d i mode text]
  (let [f (str d "/" i ".txt")]
    (spit f before)
    (steps! k (concat (cmd (str "e! " f)) [[:visible (str i ".txt")]]
                      (when (= mode :insert) [[:type "i"] [:visible "INSERT"]])))
    (let [reply (paste! k text)]
      (when-not (:bracketed reply) (throw (ex-info "the pane has bracketed paste off" reply))))
    (steps! k (concat (when (= mode :insert) [[:key "escape"] [:visible "NORMAL"]])
                      (cmd "w") [[:file f (expected mode text)]]
                      [[:type "u"]] (cmd (str "w! " f ".undone")) [[:file (str f ".undone") before]]))))

(defn property! [k d]
  (let [r (java.util.Random. seed)]
    (dotimes [i trials]
      (let [mode (if (even? i) :insert :normal) text (gen-text r)]
        (try (trial! k d i mode text)
             (catch Exception e
               (println "FAIL trial" i mode "PASTE_SEED" seed "pasted" (pr-str (subs text 0 (min 200 (count text)))))
               (throw e)))))
    (println "ok  " trials "pastes arrived verbatim and undid as one edit; PASTE_SEED" seed)))

(defn bench! [k d]
  (doseq [n [10 50 200]]
    (let [f (str d "/bench" n ".txt")
          text (str/join (map #(format "line %03d of a pasted text\n" %) (range n)))]
      (steps! k (concat (cmd (str "e! " f)) [[:visible (str "bench" n)] [:type "i"] [:visible "INSERT"]]))
      (let [t0 (System/nanoTime)
            {:keys [bracketed]} (paste! k (str text "THE-END"))]
        (steps! k [[:visible "THE-END"]])
        (println (format "%5d bytes  %7.1f ms  bracketed %s" (count text) (/ (- (System/nanoTime) t0) 1e6) bracketed)))
      (steps! k (concat [[:key "escape"] [:visible "NORMAL"]] (cmd "w"))))))

(defn -main []
  (let [d (str (fs/create-temp-dir {:prefix "tern-paste-"}))
        _ (doseq [x ["home" "cfg"]] (fs/create-dirs (str d "/" x)))
        k (start! d)]
    (try
      (steps! k [[:visible "NORMAL"]])
      (let [mode (:mode (first (:tabs (kd/ctl-json k "status"))))]
        (when-not (= "native_sgtg2" mode) (throw (ex-info "Tern is not on the native surface" {:mode mode}))))
      (if (some #{"--bench"} *command-line-args*) (bench! k d) (property! k d))
      (catch Exception e
        (println "FAIL" (ex-message e) (pr-str (ex-data e)))
        (System/exit 1))
      (finally (kd/stop! k) (fs/delete-tree d)))))

(-main)
