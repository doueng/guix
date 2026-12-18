(define-module (engstrand packages factd)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages zig)
  #:use-module (engstrand packages zig-helpers)
  #:use-module (guix build-system gnu)
  #:use-module (guix gexp)
  #:use-module ((guix licenses) #:prefix license:)
  #:use-module (guix packages)
  #:export (factd))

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

(define-public factd
  (package
    (name "factd")
    (version "0.1.0")
    (source (repo-zig-source "desktop/build/factd" "factd-checkout"
                             '("build.zig" "build.zig.zon" "src")))
    (build-system gnu-build-system)
    (supported-systems '("aarch64-linux"))
    (native-inputs (list zig-0.17))
    (arguments
     (list
      #:tests? #f
      #:phases
      #~(modify-phases %standard-phases
          (delete 'configure)
          (add-after 'unpack 'add-virke
            (lambda _
              (mkdir-p "deps")
              (copy-recursively #$(local-file (virke-source-dir) "virke-src"
                                              #:recursive? #t
                                              #:select? keep-virke-file?)
                                "deps/virke"
                                #:log (%make-void-port "w"))))
          (replace 'build
            (lambda _
              (setenv "ZIG_GLOBAL_CACHE_DIR" "/tmp/factd-zig-cache")
              (setenv "ZIG_LOCAL_CACHE_DIR" "/tmp/factd-zig-local")
              (invoke "zig" "build" "--release=safe" "--prefix" #$output)))
          (delete 'install))))
    (home-page "https://github.com/doueng/guix")
    (synopsis "Single-writer mmap fact store daemon (virke.facts)")
    (description
     "factd drains per-producer lock-free SPSC shared-memory rings and serves
synchronous durable commits over $XDG_RUNTIME_DIR/virke-facts/factd.sock into
16 KB page-aligned immutable EAVT/AVET segments under ~/.local/state/virke-facts.")
    (license license:gpl3+)))
