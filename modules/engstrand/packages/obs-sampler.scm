(define-module (engstrand packages obs-sampler)
  #:use-module (engstrand packages zig)
  #:use-module (engstrand packages zig-helpers)
  #:use-module (gnu packages compression)
  #:use-module (gnu packages sqlite)
  #:use-module (guix build-system zig)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module ((guix licenses) #:prefix license:))

;; obs's resident sampler (T465), from desktop/build/obs-sampler as a static
;; aarch64 musl binary with SQLite's amalgamation, from Guix's sqlite source,
;; compiled in.
(define-public obs-sampler
  (package
    (name "obs-sampler")
    (version "0.1.0")
    (source (repo-zig-source "desktop/build/obs-sampler" "obs-sampler-checkout"))
    (build-system zig-build-system)
    (arguments
     (list
      #:zig zig-0.17
      #:zig-build-target "aarch64-linux-musl"
      #:zig-release-type "safe"
      #:install-source? #f
      #:phases
      #~(modify-phases #$(zig-warm-cache-phases)
          ;; build.zig compiles sqlite/sqlite3.c by default.
          (add-after 'unpack 'unpack-sqlite
            (lambda _
              (mkdir "sqlite")
              (invoke "tar" "xf" #$(package-source sqlite) "-C" "sqlite"
                      "--strip-components=1" "--wildcards" "*/sqlite3.c" "*/sqlite3.h"))))))
    (native-inputs (list zstd))
    (supported-systems '("aarch64-linux"))
    (home-page "https://github.com/doueng/guix")
    (synopsis "Sample memory, CPU, power and pressure into obs's SQLite store")
    (description
     "obs-sampler stays resident and samples the machine into
~/.local/state/obs/obs.db each minute, every five seconds while memory stalls
or the CPU is pegged, and runs obs alert every five minutes.")
    (license (list license:gpl3+ license:public-domain))))
