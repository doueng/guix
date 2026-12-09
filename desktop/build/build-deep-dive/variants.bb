#!/usr/bin/env bb
;; T388: build variants.scm's packages through Guix (offloaded to
;; guix-builder, since the laptop runs --max-jobs=0) and print, for each, the
;; wall time on the laptop and the phase times from the build log.
;;
;;   variants.bb NONCE PROJECT:VARIANT ...     e.g. 21 tern:base tern:warm
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def here (str (fs/parent (fs/real-path *file*))))
(def repo (str (fs/normalize (fs/path here ".." ".." ".."))))
(def guix (str (System/getProperty "user.home") "/.config/guix/current/bin/guix"))

(defn guix-build [env & args]
  (apply p/shell {:out :string :err :string :continue true :dir repo
                  :extra-env env}
         guix "build" "-L" here "-L" (str repo "/modules") "-f" (str here "/variants.scm") args))

(defn phases [drv]
  (let [log (str/trim (:out (p/shell {:out :string :continue true} guix "build" "--log-file" drv)))
        text (:out (p/shell {:out :string :continue true} "bash" "-c" (str "zcat -f " log)))]
    (into (sorted-map)
          (for [[_ ph s] (re-seq #"phase `([^']+)' \S+ after ([0-9.]+) seconds" text)
                :let [s (parse-double s)] :when (>= s 0.5)]
            [ph s]))))

(let [[nonce & specs] *command-line-args*]
  (doseq [spec specs
          :let [[project variant] (str/split spec #":")
                env {"PROJECT" project "VARIANT" variant "NONCE" nonce}
                drv (str/trim (:out (guix-build env "-d")))
                t0 (System/nanoTime)
                r (guix-build env)
                wall (/ (- (System/nanoTime) t0) 1e9)
                ph (phases drv)]]
    (prn {:project project :variant variant :nonce nonce :exit (:exit r)
          :wall-s (Math/round wall) :phases-s (Math/round (reduce + 0 (vals ph)))
          :phases ph :drv drv})
    (when-not (zero? (:exit r)) (binding [*out* *err*] (println (str/join "\n" (take-last 8 (str/split-lines (:err r)))))))
    (flush)))