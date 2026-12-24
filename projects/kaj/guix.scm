;; Guix package recipe for kaj (Zig + Malm SGTG v2 session multiplexer daemon).
(use-modules (guix build-system gnu)
             (guix gexp)
             ((guix licenses) #:prefix license:)
             (guix packages)
             (guix utils))

(define %source-dir (dirname (current-filename)))
(define %zig-0.17 (primitive-load (string-append %source-dir "/deps/virke/zig.scm")))

(define %virke-dir (canonicalize-path (string-append %source-dir "/deps/virke")))

(define (keep-virke? file stat)
  (not (or (string-contains file "/.jj")
           (string-contains file "/.git")
           (string-contains file "/.zig-cache")
           (string-contains file "/zig-out"))))

(define (keep-source? file stat)
  (not (or (string-contains file "/.jj")
           (string-contains file "/.git")
           (string-contains file "/.zig-cache")
           (string-contains file "/zig-out")
           (string-contains file "/deps"))))

(package
  (name "kaj")
  (version "0.1.0")
  (source (local-file %source-dir "kaj-src" #:recursive? #t #:select? keep-source?))
  (build-system gnu-build-system)
  (supported-systems '("aarch64-linux"))
  (native-inputs (list %zig-0.17))
  (arguments
   (list
    #:tests? #f
    #:phases
    #~(modify-phases %standard-phases
        (delete 'configure)
        (add-after 'unpack 'add-virke
          (lambda _
            (mkdir-p "deps")
            (copy-recursively #$(local-file %virke-dir "virke-src"
                                            #:recursive? #t
                                            #:select? keep-virke?)
                              "deps/virke")))
        (replace 'build
          (lambda _
            (setenv "ZIG_GLOBAL_CACHE_DIR" "/tmp/kaj-zig-cache")
            (setenv "ZIG_LOCAL_CACHE_DIR" "/tmp/kaj-zig-local")
            (invoke "zig" "build" "-Drelease=true" "--prefix" #$output)))
        (delete 'install))))
  (home-page "https://github.com/doueng/kaj")
  (synopsis "Zig/Malm SGTG v2 session multiplexer retiring closed-source Rex")
  (description "Single-process Zig and Malm multiplexer speaking SGTG v2 directly
to segel with OSC 7577 verified resume, tiny-finger hints, and binary phone deltas.")
  (license license:expat))
