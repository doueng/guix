#!/usr/bin/env snabb
;; T388 build deep dive: time the Zig dev loop of each project on guix-builder
;; (never on the laptop). docs/build-deep-dive.html reports the results.
;;
;;   bench.bb ship                 copy the checkouts' working copies, the C
;;                                 sources (~/.cache/snabb/src) and virke there
;;   bench.bb run PROJECT [N]      N rounds (default 1) of: cold Debug, no-op,
;;                                 one-line edit, test twice, cold ReleaseSafe,
;;                                 ReleaseSafe edit; prints one EDN map per step
;;   bench.bb parallel             a one-line ReleaseSafe edit in tern, snabb
;;                                 and skal, built one after another and then
;;                                 all three at once (is --max-jobs=1 the limit?)
;;   bench.bb clean                remove the work directory on the builder
;;
;; The edit inserts std.mem.doNotOptimizeAway(@as(u64, K)) as the first
;; statement of main, so it changes machine code (a comment edit would be
;; skipped by the compiler) and is undone at the end.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def home (System/getProperty "user.home"))
(def host (or (System/getenv "BUILDER") "guix-builder.tailbf68ad.ts.net"))
(def key (str home "/.config/guix-builder/deploy_ed25519"))
(def ssh ["ssh" "-i" key "-p" "2222" "-o" (str "HostKeyAlias=" host) "-o" "BatchMode=yes"
          "-o" "IdentitiesOnly=yes" (str "root@" host)])
(def work "/var/tmp/w539")
(def zig (or (System/getenv "ZIG") "/gnu/store/sjs9ris3fapl5g8dv2aa61zp6mrm9249-zig-0.17.1/bin/zig"))
(def gnu-time "/gnu/store/7hkmhm54gfq7nzpy4s9ny6mz2ydf3420-time-1.10/bin/time")
(def projects (str home "/projects"))
(def guix-repo (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." ".."))))

(def cdeps "-Dpcre2=WORK/csrc/pcre2-10.47 -Dsqlite=WORK/csrc/sqlite-autoconf-3530400 -Dzlib=WORK/csrc/zlib-1.3.1")

;; dir under WORK/src, the file whose main gets the edit, extra build flags
(def specs
  {"roder" {:dir "roder" :main "src/main.zig" :flags ""}
   "virke" {:dir "virke" :main nil :flags ""}
   "skal"  {:dir "skal" :main "native/main.zig" :flags cdeps}
   "snabb" {:dir "snabb" :main "runtime/main.zig" :flags cdeps}
   "tern"  {:dir "tern" :main "src/main.zig" :flags cdeps}
   "segel" {:dir "segel" :main "src/main.zig" :flags cdeps}})

(def excludes [".zig-cache" "zig-out" ".jj" ".git" "build" "results" "rel" "node_modules" "deps"])

(defn run! [& cmd] (let [r @(p/process (vec cmd) {:inherit true})] (when-not (zero? (:exit r)) (System/exit (:exit r)))))

(defn ship []
  (run! "bash" "-c"
        (str "tar -C " projects " " (str/join " " (map #(str "--exclude=" %) excludes))
             " -czf - tern snabb segel skal virke"
             " | " (str/join " " ssh) " 'mkdir -p " work "/src && tar -C " work "/src -xzf -'"))
  (run! "bash" "-c" (str "tar -C " guix-repo "/desktop/build --exclude=.zig-cache --exclude=zig-out -czf - roder | "
                           (str/join " " ssh) " 'tar -C " work "/src -xzf -'"))
  (run! "bash" "-c" (str "tar -C " home "/.cache/snabb/src -czf - . | " (str/join " " ssh)
                           " 'mkdir -p " work "/csrc && tar -C " work "/csrc -xzf -'"))
  ;; deps/snabb and virke's fetched copy, as each checkout has them locally
  (run! "bash" "-c" (str "tar -C " projects "/tern -czf - zig-pkg | " (str/join " " ssh)
                           " 'cd " work "/src && mkdir -p zp && tar -C zp -xzf - && for d in tern segel skal; do mkdir -p $d/deps && ln -sfn ../../snabb $d/deps/snabb; done; for d in tern snabb segel skal; do cp -a zp/zig-pkg $d/; done'")))

(defn remote-script [project rounds]
  (let [{:keys [dir main flags]} (specs project)
        flags (str/replace flags "WORK" work)
        t (fn [label cmd] (str "s=$(date +%s.%N); " gnu-time " -q -f '%e %M %U' -o /tmp/w539.t " cmd " >/tmp/w539.out 2>&1; rc=$?; "
                               "read e m u < /tmp/w539.t 2>/dev/null; echo \"{:project \\\"" project "\\\" :step :" label " :round $r :s ${e:-nil} :user-s ${u:-nil} :rss-mb $(( ${m:-0} / 1024 )) :exit $rc}\"; "
                               "[ $rc -ne 0 ] && tail -5 /tmp/w539.out >&2; true"))
        build (str zig " build " flags)
        edit (fn [k] (if main
                       (str "awk -v k=" k " 'BEGIN{d=0} {print} !d && /pub fn main\\(/ {f=1} f && !d && /\\{ *$/ {print \"    std.mem.doNotOptimizeAway(@as(u64, \" k \"));\"; d=1}' "
                            main ".orig > " main)
                       "true"))]
    (str/join "\n"
              ["set -u" (str "cd " work "/src/" dir)
               (str "export ZIG_GLOBAL_CACHE_DIR=" work "/gc-" project)
               (when main (str "[ -f " main ".orig ] || cp " main " " main ".orig"))
               (str "for r in $(seq 1 " rounds "); do")
               (str "rm -rf .zig-cache $ZIG_GLOBAL_CACHE_DIR zig-out")
               (when main (str "cp " main ".orig " main))
               (if main (t "debug-cold" build) "true")
               (if main (t "debug-noop" build) "true")
               (when main (str (edit 1) "; " (t "debug-edit" build)))
               (t "test-1" (str build " test"))
               (t "test-again" (str build " test"))
               (when main (str "cp " main ".orig " main "; " (t "release-cold" (str build " --release=safe"))))
               (when main (str (edit 2) "; " (t "release-edit" (str build " --release=safe"))))
               (when main (str "cp " main ".orig " main))
               "done"
               (str "du -sm .zig-cache $ZIG_GLOBAL_CACHE_DIR 2>/dev/null | awk '{print \";; cache-mb\", $1, $2}'")])))

(defn bench [project rounds]
  (let [script (remote-script project rounds)]
    (run! "bash" "-c" (str (str/join " " ssh) " 'cat > " work "/run-" project ".sh'" " <<'EOF'\n" script "\nEOF"))
    (run! "bash" "-c" (str (str/join " " ssh) " 'nice -n 5 bash " work "/run-" project ".sh'"))))

(def parallel-script
  (str/join "\n"
   [(str "Z=" zig "; T=" gnu-time "; W=" work)
    "CD=\"-Dpcre2=$W/csrc/pcre2-10.47 -Dsqlite=$W/csrc/sqlite-autoconf-3530400 -Dzlib=$W/csrc/zlib-1.3.1\""
    "edit() { [ -f $1.orig ] || cp $1 $1.orig; awk -v k=$2 'BEGIN{d=0} {print} !d && /pub fn main\\(/ {f=1} f && !d && /\\{ *$/ {print \"    std.mem.doNotOptimizeAway(@as(u64, \" k \"));\"; d=1}' $1.orig > $1; }"
    "one() { cd $W/src/$1; ZIG_GLOBAL_CACHE_DIR=$W/gc-$1 $T -q -f \"$1 $2 %e s %M KB\" -o /tmp/par-$1.t $Z build $CD --release=safe >/dev/null 2>&1; cat /tmp/par-$1.t; }"
    "setall() { edit $W/src/tern/src/main.zig $1; edit $W/src/snabb/runtime/main.zig $1; edit $W/src/skal/native/main.zig $1; }"
    "setall 31; s=$(date +%s); one tern seq; one snabb seq; one skal seq; echo seq-total $(( $(date +%s) - s ))"
    "setall 32; s=$(date +%s); one tern par & one snabb par & one skal par & wait; echo par-total $(( $(date +%s) - s ))"
    "for f in tern/src/main.zig snabb/runtime/main.zig skal/native/main.zig; do cp $W/src/$f.orig $W/src/$f; done"]))

(let [[cmd a b] *command-line-args*]
  (case cmd
    "ship" (ship)
    "run" (bench a (or b "1"))
    "parallel" (run! "bash" "-c" (str (str/join " " ssh) " bash -s <<'EOF'\n" parallel-script "\nEOF"))
    "clean" (run! "bash" "-c" (str (str/join " " ssh) " 'rm -rf " work "'"))
    (do (println "usage: bench.bb ship | run PROJECT [ROUNDS] | parallel | clean") (System/exit 2))))