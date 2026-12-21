(define-module (engstrand packages obs-sampler)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages zig)
  #:use-module (engstrand packages zig-helpers)
  #:use-module (gnu packages compression)
  #:use-module (gnu packages sqlite)
  #:use-module (guix build-system zig)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module ((guix licenses) #:prefix license:))

(define (virke-source-dir)
  (checkout-dir "VIRKE_DIR" "virke"))

(define (path-has-dir? file dir)
  (or (string-contains file (string-append "/" dir "/"))
      (string-suffix? (string-append "/" dir) file)))

(define (keep-virke-file? file _stat)
  (not (or (path-has-dir? file ".jj")
           (path-has-dir? file ".git")
           (path-has-dir? file ".zig-cache")
           (path-has-dir? file "zig-out"))))

(define-public obs-sampler
  (package
    (name "obs-sampler")
    (version "0.1.0")
    (source (repo-zig-source "desktop/build/obs-sampler" "obs-sampler-checkout"
                             '("build.zig" "build.zig.zon" "src")))
    (build-system zig-build-system)
    (arguments
     (list
      #:zig zig-0.17
      #:zig-build-target "aarch64-linux-musl"
      #:zig-release-type "safe"
      #:install-source? #f
      #:zig-build-flags (j313-handoff-flags)
      #:zig-test-flags (j313-handoff-flags)
      #:phases
      #~(modify-phases #$(zig-warm-cache-phases)
          (add-after 'unpack 'add-virke
            (lambda _
              (mkdir-p "deps")
              (copy-recursively #$(local-file (virke-source-dir) "virke-src"
                                              #:recursive? #t
                                              #:select? keep-virke-file?)
                                "deps/virke"
                                #:log (%make-void-port "w"))))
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
