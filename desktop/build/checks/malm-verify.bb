#!/usr/bin/env snabb
;; Runs `malm verify` and `malm quint` on one or more .malm modules.
;; Used by checks.edn rules for roder, root-helper, and beatdropd-pw.
;; --fresh also requires each module's checked-in <name>_malm.zig to equal a fresh
;; `malm emit-module --fmt`, so the Zig a daemon runs is the Zig Z3 and Quint checked
;; (needs zig: MALM_ZIG or zig on PATH).
;; A module built at two sizes (roder: real limits for the daemon, small ones
;; for the proofs) names its include dirs after the file: -I DIR for verify and
;; quint, --emit-I DIR for the freshness emit.
(ns malm-verify
  (:require [babashka.fs :as fs]
            [clojure.java.shell :as sh]
            [clojure.string :as str]))

(defn find-malm []
  (or (System/getenv "MALM")
      (let [repo (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*))))))
            cands [(str repo "/projects/malm/bin/malm")
                   (str (System/getProperty "user.home") "/projects/malm/bin/malm")]]
        (first (filter fs/executable? cands)))
      "malm"))

(defn run-cmd [cmd args]
  (let [r (apply sh/sh cmd args)]
    (when-not (str/blank? (:out r)) (print (:out r)))
    (when-not (str/blank? (:err r)) (binding [*out* *err*] (print (:err r))))
    (flush)
    (zero? (:exit r))))

(defn incs [flag dirs] (mapcat (fn [d] [flag d]) dirs))

(defn fresh? [malm {:keys [file emit-inc]}]
  (let [checked-in (str/replace file #"\.malm$" "_malm.zig")
        out (str (fs/create-temp-file {:suffix ".zig"}))]
    (try
      (cond
        (not (fs/exists? checked-in))
        (do (println (str "FAIL " file ": no checked-in " checked-in)) false)
        (not (run-cmd malm (concat ["emit-module" file] (incs "-I" emit-inc) ["-o" out "--fmt"]))) false
        (not= (slurp out) (slurp checked-in))
        (do (println (str "FAIL " checked-in " is stale: run malm emit-module " file
                          (str/join (map #(str " -I " %) emit-inc)) " -o " checked-in " --fmt"))
            false)
        :else (do (println (str "fresh " checked-in)) true))
      (finally (fs/delete-if-exists out)))))

(defn parse-args
  "FILE [-I DIR] [--emit-I DIR] ... into one map per file."
  [args]
  (loop [[a b & more :as xs] args acc []]
    (cond
      (empty? xs) acc
      (and (#{"-I" "--emit-I"} a) (empty? acc))
      (throw (ex-info (str a " must follow the .malm file it applies to") {}))
      (= a "-I") (recur more (update-in acc [(dec (count acc)) :inc] conj b))
      (= a "--emit-I") (recur more (update-in acc [(dec (count acc)) :emit-inc] conj b))
      :else (recur (rest xs) (conj acc {:file a :inc [] :emit-inc []})))))

(defn- cas-dir []
  (str (fs/path (or (System/getenv "XDG_CACHE_HOME")
                    (fs/path (System/getProperty "user.home") ".cache"))
                "varv" "cas" "malm")))

(defn- real-tool [cmd]
  (or (some-> (fs/which cmd) fs/real-path str)
      (when (fs/exists? cmd) (str (fs/real-path cmd)))
      (str cmd)))

(defn- module-cas-key [malm fresh-flag {:keys [file inc emit-inc]}]
  (let [md (java.security.MessageDigest/getInstance "SHA-256")
        checked-in (str/replace file #"\.malm$" "_malm.zig")
        z3 (or (System/getenv "MALM_Z3") (real-tool "z3"))
        z3-rlimit (or (System/getenv "MALM_Z3_RLIMIT") "")
        snabb-real (real-tool "snabb")
        quint-real (real-tool "quint")
        zig-real (when fresh-flag (or (System/getenv "MALM_ZIG") (System/getenv "ZIG") (real-tool "zig")))
        malm-real (real-tool malm)
        malm-src-dir (some-> (fs/parent malm-real) fs/parent (fs/path "src" "malm"))
        malm-src-files (if (and malm-src-dir (fs/directory? malm-src-dir))
                         (sort (map str (filter fs/regular-file? (fs/glob malm-src-dir "**.clj"))))
                         [])
        inc-files (sort (into #{}
                              (for [d (concat inc (when fresh-flag emit-inc))
                                    :when (fs/directory? d)
                                    f (fs/glob d "**.malm")
                                    :when (fs/regular-file? f)]
                                (str f))))
        all-files (cond-> (vec (concat [file] inc-files malm-src-files))
                    (and fresh-flag (fs/regular-file? checked-in)) (conj checked-in))]
    (.update md (.getBytes (str "v2|" (boolean fresh-flag) "|" malm-real "|" snabb-real "|"
                                z3 "|" z3-rlimit "|" quint-real "|" (or zig-real "") "|"
                                (pr-str inc) "|" (pr-str emit-inc)) "UTF-8"))
    (doseq [f all-files :when (fs/regular-file? f)]
      (.update md (.getBytes (str "\u0000" (str f) "\u0000") "UTF-8"))
      (.update md (fs/read-all-bytes f)))
    (format "%064x" (BigInteger. 1 (.digest md)))))

(let [fresh-flag (some #{"--fresh"} *command-line-args*)
      no-cache? (or (= "1" (System/getenv "FRESH")) (= "1" (System/getenv "MALM_NO_CACHE")))
      mods (parse-args (remove #{"--fresh"} *command-line-args*))
      malm (find-malm)]
  (when (empty? mods)
    (binding [*out* *err*] (println "usage: malm-verify.bb [--fresh] FILE.malm [-I DIR] [--emit-I DIR] ..."))
    (System/exit 2))
  (let [ok? (every? (fn [{:keys [file inc] :as m}]
                      (let [k (module-cas-key malm fresh-flag m)
                            stamp (str (fs/path (cas-dir) (str (fs/file-name file) "-" k)))]
                        (if (and (not no-cache?) (fs/exists? stamp))
                          (do (println (str "cached " file)) true)
                          (let [pass? (and (or (not fresh-flag) (fresh? malm m))
                                           (run-cmd malm (concat ["verify" file] (incs "-I" inc)))
                                           ;; malm quint needs a machine; a constants-only module has none.
                                           (or (not (str/includes? (slurp file) "(defmachine"))
                                               (run-cmd malm (concat ["quint" file] (incs "-I" inc)))))]
                            (when pass?
                              (fs/create-dirs (cas-dir))
                              (let [tmp (str stamp ".tmp." (.pid (java.lang.ProcessHandle/current)))]
                                (spit tmp (str (java.time.Instant/now) "\n"))
                                (fs/move tmp stamp {:replace-existing true :atomic-move true})))
                            pass?))))
                    mods)]
    (System/exit (if ok? 0 1))))
