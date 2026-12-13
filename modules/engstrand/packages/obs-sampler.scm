(define-module (engstrand packages obs-sampler)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages zig)
  #:use-module (gnu packages compression)
  #:use-module (gnu packages sqlite)
  #:use-module (guix build-system zig)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module ((guix licenses) #:prefix license:))

;; obs's resident sampler (T465), from desktop/build/obs-sampler as a static
;; aarch64 musl binary with SQLite's amalgamation, from Guix's sqlite source,
;; compiled in. What the build reads, so a change to its test rebuilds nothing.
(define %obs-sampler-dir (string-append %repo-dir "/desktop/build/obs-sampler"))

(define (source-file? file stat)
  (or (string=? file %obs-sampler-dir)
      (let ((rel (string-drop file (+ 1 (string-length %obs-sampler-dir)))))
        (and (member (car (string-split rel #\/)) '("build.zig" "src"))
             (not (member (basename file) '(".zig-cache" "zig-out")))))))

(define-public obs-sampler
  (package
    (name "obs-sampler")
    (version "0.1.0")
    (source (local-file %obs-sampler-dir "obs-sampler-checkout"
                        #:recursive? #t
                        #:select? source-file?))
    (build-system zig-build-system)
    (arguments
     (list
      #:zig zig-0.17
      #:zig-build-target "aarch64-linux-musl"
      #:zig-release-type "safe"
      #:install-source? #f
      #:phases
      #~(modify-phases %standard-phases
          ;; zig-build-system points Zig at glibc; the sampler links Zig's own musl.
          (add-after 'configure 'use-zig-musl
            (lambda _ (unsetenv "ZIG_LIBC")))
          ;; build.zig compiles sqlite/sqlite3.c by default.
          (add-after 'unpack 'unpack-sqlite
            (lambda _
              (mkdir "sqlite")
              (invoke "tar" "xf" #$(package-source sqlite) "-C" "sqlite"
                      "--strip-components=1" "--wildcards" "*/sqlite3.c" "*/sqlite3.h")))
          ;; Zig's build runner, compiled once, instead of 150 s per build.
          (add-after 'configure 'warm-zig-cache
            (lambda _
              (copy-recursively #$zig-cache "/tmp/zig-cache" #:log (%make-void-port "w"))
              (for-each make-file-writable (find-files "/tmp/zig-cache" #:directories? #t)))))))
    (native-inputs (list zstd))
    (supported-systems '("aarch64-linux"))
    (home-page "https://github.com/doueng/guix")
    (synopsis "Sample memory, CPU, power and pressure into obs's SQLite store")
    (description
     "obs-sampler stays resident and samples the machine into
~/.local/state/obs/obs.db each minute, every five seconds while memory stalls
or the CPU is pegged, and runs obs alert every five minutes.")
    (license (list license:gpl3+ license:public-domain))))
