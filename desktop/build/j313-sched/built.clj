(ns j313-sched.built
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(def here (str (fs/canonicalize (fs/parent *file*))))
(def modules-dir (str (fs/canonicalize (str here "/../../../modules"))))

(defn- ensure-vmlinux-h! [dir]
  (if-let [env-h (System/getenv "VMLINUX_H")]
    (do (fs/copy env-h (str dir "/vmlinux.h") {:replace-existing true})
        (str dir "/vmlinux.h"))
    (do
      (when-not (fs/exists? "/sys/kernel/btf/vmlinux")
        (throw (ex-info "Need /sys/kernel/btf/vmlinux or VMLINUX_H to build j313_sched.bpf.o" {})))
      (let [out (str dir "/vmlinux.h")]
        (p/shell {:out out}
                 "guix" "shell" "bpftool" "--"
                 "bpftool" "btf" "dump" "file" "/sys/kernel/btf/vmlinux" "format" "c")
        out))))

(defn build-all!
  "Compile j313_sched.bpf.c with clang-19 and build j313-schedd + j313-schedctl via zig-0.17."
  [& {:keys [test?]}]
  (let [tmp (str (fs/create-temp-dir {:prefix "j313-sched-build-"}))]
    (try
      (ensure-vmlinux-h! tmp)
      (let [bpf-o (str tmp "/j313_sched.bpf.o")]
        (p/shell {:dir here :out *err*}
                 "guix" "shell" "clang-toolchain@19" "libbpf" "--"
                 "clang" "-target" "bpf" "-O2" "-g" "-Wall" "-Werror"
                 "-D__TARGET_ARCH_arm64"
                 "-isystem" tmp
                 "-I" (str here "/src")
                 "-c" (str here "/src/j313_sched.bpf.c")
                 "-o" bpf-o)
        (if test?
          (p/shell {:dir here :out *err*}
                   "guix" "shell" "-L" modules-dir
                   "-e" "(@ (engstrand packages zig) zig-0.17)"
                   "libbpf" "pkg-config" "elfutils" "zlib" "zstd" "--"
                   "zig" "build" "test")
          (p/shell {:dir here :out *err*}
                   "guix" "shell" "-L" modules-dir
                   "-e" "(@ (engstrand packages zig) zig-0.17)"
                   "libbpf" "pkg-config" "elfutils" "zlib" "zstd" "--"
                   "zig" "build" "--release=safe" (str "-Dbpf_obj=" bpf-o)))
        {:daemon (str here "/zig-out/bin/j313-schedd")
         :ctl    (str here "/zig-out/bin/j313-schedctl")})
      (finally (fs/delete-tree tmp)))))

(when (= *file* (System/getProperty "babashka.file"))
  (case (first *command-line-args*)
    "test"  (build-all! :test? true)
    "build" (build-all! :test? false)
    (binding [*out* *err*] (println "usage: built.clj [test|build]") (System/exit 2))))
