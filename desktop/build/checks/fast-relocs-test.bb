#!/usr/bin/env snabb
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(def guix (or (System/getenv "GUIX") (str (fs/home) "/.config/guix/current/bin/guix")))
(def build? (boolean (some #{"--build"} *command-line-args*)))

(defn out [& args]
  (let [{:keys [exit out err]} (apply p/sh args)]
    (when-not (zero? exit)
      (throw (ex-info (str (str/join " " args) " failed") {:exit exit :out out :err err})))
    (str/trim out)))

(defn reloc-summary [so-path]
  (let [dyn (out "readelf" "-d" so-path)
        relr? (str/includes? dyn "(RELR)")
        relrsz (some-> (re-find #"\(RELRSZ\)\s+(\d+)" dyn) second parse-long)
        relasz (some-> (re-find #"\(RELASZ\)\s+(\d+)" dyn) second parse-long)
        relocs (str/split-lines (out "readelf" "-Wr" so-path))
        same-jump (count (filter (fn [line]
                                   (let [[off _ typ symval] (str/split (str/trim line) #"\s+")]
                                     (and off (re-matches #"[0-9a-f]+" off)
                                          (= typ "R_AARCH64_JUMP_SLOT")
                                          symval (not= symval "0000000000000000"))))
                                 relocs))]
    {:relr? relr? :relrsz relrsz :relasz relasz :same-jump same-jump}))

(def fast-checks
  (let [expr (str "(begin"
                  " (use-modules (guix packages) (gnu packages python) (gnu packages guile)"
                  "              (engstrand packages fast-relocs))"
                  " (define (same-meta? a b)"
                  "   (and (equal? (package-name a) (package-name b))"
                  "        (equal? (package-version a) (package-version b))"
                  "        (equal? (package-outputs a) (package-outputs b))))"
                  " (format #t \"~a ~a ~a ~a ~a ~a~%\""
                  "   (same-meta? python python-fast)"
                  "   (same-meta? guile-3.0-latest guile-3.0-latest-fast)"
                  "   (eq? (fast-relocs-package python) python-fast)"
                  "   (eq? (fast-relocs-package guile-3.0-latest) guile-3.0-latest-fast)"
                  "   (hidden-package? python-fast)"
                  "   (hidden-package? guile-3.0-latest-fast)))")
        tmp (str (fs/create-temp-dir {:prefix "fast-relocs-"}))
        script (str tmp "/check.scm")
        _ (spit script expr)
        flags (try (str/split (out {:dir root} guix "repl" "-L" "modules" "--" script) #"\s+")
                   (finally (fs/delete-tree tmp)))
        drvs (str/split-lines
              (out {:dir root} guix "build" "-L" "modules" "-d"
                   "-e" "(@ (gnu packages python) python)"
                   "-e" "(@ (engstrand packages fast-relocs) python-fast)"
                   "-e" "(@ (gnu packages guile) guile-3.0-latest)"
                   "-e" "(@ (engstrand packages fast-relocs) guile-3.0-latest-fast)"))
        [py-base py-fast guile-base guile-fast] drvs]
    [[(= flags ["#t" "#t" "#t" "#t" "#t" "#t"])
      (str "fast-relocs preserves graft metadata, maps packages, and stays hidden: " (str/join " " flags))]
     [(not= py-base py-fast)
      (str "python-fast derivation differs from upstream python (" py-fast ")")]
     [(not= guile-base guile-fast)
      (str "guile-3.0-latest-fast derivation differs from upstream guile (" guile-fast ")")]]))

(def build-checks
  (when build?
    (let [py-out (first (filter #(fs/exists? (str % "/bin/python3"))
                                (str/split-lines
                                 (out {:dir root} guix "build" "-L" "modules"
                                      "-e" "(@ (engstrand packages fast-relocs) python-fast)"))))
          guile-out (first (filter #(fs/exists? (str % "/bin/guile"))
                                   (str/split-lines
                                    (out {:dir root} guix "build" "-L" "modules"
                                         "-e" "(@ (engstrand packages fast-relocs) guile-3.0-latest-fast)"))))
          py-so (str (first (fs/glob (str py-out "/lib") "libpython3.*.so.1.0")))
          guile-so (str (first (fs/glob (str guile-out "/lib") "libguile-3.0.so.1.*")))
          py-info (reloc-summary py-so)
          guile-info (reloc-summary guile-so)
          py-smoke (out (str py-out "/bin/python3") "-c"
                        "import ctypes, sqlite3, ssl, sysconfig; cf = sysconfig.get_config_var('CFLAGS'); lf = sysconfig.get_config_var('LDFLAGS'); assert '-O3' in cf and '-O2' not in cf, cf; assert lf.count('pack-relative-relocs') == 1, lf; print(sqlite3.sqlite_version, bool(ssl.OPENSSL_VERSION), ctypes.sizeof(ctypes.c_void_p))")
          guile-smoke (out (str guile-out "/bin/guile") "--no-auto-compile" "-c"
                           "(use-modules (system foreign)) (display (sizeof int))")]
      [[(:relr? py-info)
        (str "libpython has DT_RELR (RELRSZ=" (:relrsz py-info) " RELASZ=" (:relasz py-info) ")")]
       [(zero? (:same-jump py-info))
        (str "libpython has 0 same-DSO JUMP_SLOT relocations (got " (:same-jump py-info) ")")]
       [(:relr? guile-info)
        (str "libguile has DT_RELR (RELRSZ=" (:relrsz guile-info) " RELASZ=" (:relasz guile-info) ")")]
       [(zero? (:same-jump guile-info))
        (str "libguile has 0 same-DSO JUMP_SLOT relocations (got " (:same-jump guile-info) ")")]
       [(not (str/blank? py-smoke))
        (str "python-fast C-extension smoke test passed: " py-smoke)]
       [(= "4" guile-smoke)
        (str "guile-3.0-latest-fast FFI smoke test passed: sizeof(int)=" guile-smoke)]])))

(def results (concat fast-checks build-checks))
(doseq [[ok msg] results] (println (if ok "ok  " "FAIL") msg))
(System/exit (if (every? first results) 0 1))
