(define-module (engstrand packages j313-sched)
  #:use-module (engstrand asahi kernel)
  #:use-module (engstrand packages zig)
  #:use-module (engstrand packages zig-helpers)
  #:use-module (gnu packages compression)
  #:use-module (gnu packages elf)
  #:use-module (gnu packages linux)
  #:use-module (gnu packages llvm)
  #:use-module (gnu packages pkg-config)
  #:use-module (guix build-system gnu)
  #:use-module (guix gexp)
  #:use-module ((guix licenses) #:prefix license:)
  #:use-module (guix packages)
  #:export (j313-sched))

(define-public j313-sched
  (package
    (name "j313-sched")
    (version "0.1.0")
    (source (repo-zig-source "desktop/build/j313-sched" "j313-sched-checkout"
                             '("build.zig" "build.zig.zon" "src")))
    (build-system gnu-build-system)
    (supported-systems '("aarch64-linux"))
    (inputs (list libbpf elfutils zlib zstd))
    (native-inputs
     (list zig-0.17
           clang-19
           pkg-config
           `(,linux-asahi "module-builder")))
    (arguments
     (list
      #:tests? #f
      #:phases
      #~(modify-phases %standard-phases
          (delete 'configure)
          (replace 'build
            (lambda* (#:key inputs #:allow-other-keys)
              (let* ((vmlinux-dir
                      (dirname (search-input-file
                                inputs "lib/modules/build/include/vmlinux.h")))
                     (libbpf-inc
                      (string-append #$(this-package-input "libbpf") "/include"))
                     (bpf-obj "/tmp/j313_sched.bpf.o"))
                (invoke "clang" "-target" "bpf" "-O2" "-g" "-Wall" "-Werror"
                        (string-append "-fdebug-prefix-map=" vmlinux-dir "=/vmlinux")
                        (string-append "-fdebug-prefix-map=" libbpf-inc "=/libbpf")
                        "-D__TARGET_ARCH_arm64"
                        "-isystem" vmlinux-dir
                        "-isystem" libbpf-inc
                        "-Isrc"
                        "-c" "src/j313_sched.bpf.c"
                        "-o" bpf-obj)
                (setenv "ZIG_GLOBAL_CACHE_DIR" "/tmp/j313-sched-zig-cache")
                (setenv "ZIG_LOCAL_CACHE_DIR" "/tmp/j313-sched-zig-local")
                (let ((rpath (string-join
                              (map (lambda (p) (string-append p "/lib"))
                                   (list #$(this-package-input "libbpf")
                                         #$(this-package-input "elfutils")
                                         #$(this-package-input "zlib")
                                         #$(this-package-input "zstd")))
                              ":")))
                  ;; Name the glibc target and loader: Zig's native detection finds no
                  ;; /usr/bin/env in the build container and falls back to musl, leaving
                  ;; an interpreter (/lib/ld-musl-aarch64.so.1) Guix does not have.
                  (invoke "zig" "build" "--release=safe"
                          "-Dtarget=aarch64-linux-gnu.2.41"
                          (string-append "-Ddynamic-linker="
                                         (search-input-file inputs "lib/ld-linux-aarch64.so.1"))
                          (string-append "-Dbpf_obj=" bpf-obj)
                          (string-append "-Drpath=" rpath)
                          "--prefix" #$output)))))
          (delete 'install))))
    (home-page "https://github.com/doueng/guix")
    (synopsis "J313 M1 4E+4P sched_ext BPF scheduler daemon and CLI")
    (description
     "j313-sched provides j313-schedd and j313-schedctl: a custom Linux
sched_ext BPF scheduler tailored to the fanless Apple M1 MacBook Air (J313),
driven live via pinned BPF maps by segel, root-helper, and obs-sampler.")
    (license license:gpl3+)))
