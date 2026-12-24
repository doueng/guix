;; ane-d for Guix: guix build -f guix.scm builds bin/ane-d from this
;; checkout, a static aarch64 musl binary for the M1. Running it needs the
;; omarchy-ane `ane` module bound (/dev/accel/accel0).
(use-modules (guix packages)
             (guix gexp)
             (guix git-download)
             (guix build-system zig)
             ((guix licenses) #:prefix license:))

(define %source-dir (dirname (current-filename)))

;; Zig 0.17.1, which Guix does not package yet (zig.scm).
(define zig-0.17 (primitive-load (string-append %source-dir "/zig.scm")))

;; virke (github.com/doueng/virke) at the commit build.zig.zon pins, for
;; virke-guard in the tests; zig-build-system finds it under src/zig.
(define virke
  (let ((commit "c6329026d0fa8f0aec6c1a96422534fced71a9c0"))
    (package
      (name "virke")
      (version "0.3.0")
      (source (origin
                (method git-fetch)
                (uri (git-reference (url "https://github.com/doueng/virke") (commit commit)))
                (file-name (git-file-name name version))
                (sha256 (base32 "0c1g5ijabd73pvpbvi5d94pvwwwpr2nhc1jcxs18gr805bkj1pcr"))))
      (build-system zig-build-system)
      (arguments (list #:zig zig-0.17 #:skip-build? #t #:tests? #f))
      (home-page "https://github.com/doueng/virke")
      (synopsis "Zig modules shared by snabb, Tern, segel, skal, eko and ane-d")
      (description "virke's source, for zig-build-system.")
      (license license:expat))))

(define (source-file? file stat)
  (or (string=? file %source-dir)
      (let ((rel (string-drop file (+ 1 (string-length %source-dir)))))
        (and (member (car (string-split rel #\/)) '("build.zig" "build.zig.zon" "src"))
             (not (member (basename file) '(".zig-cache" "zig-out" "zig-pkg")))))))

(package
  (name "ane-d")
  (version "0.1.0")
  (source (local-file %source-dir "ane-d-checkout" #:recursive? #t #:select? source-file?))
  (build-system zig-build-system)
  (arguments
   (list
    #:zig zig-0.17
    #:zig-build-target "aarch64-linux-musl"
    #:zig-release-type "safe"
    #:install-source? #f
    #:zig-build-flags #~(list "-Dcpu=apple_m1")
    ;; check.sh runs the tests (the device steps need the ANE).
    #:tests? #f
    #:phases
    #~(modify-phases %standard-phases
        (add-after 'configure 'use-zig-musl
          (lambda _ (unsetenv "ZIG_LIBC"))))))
  (native-inputs (list virke))
  (supported-systems '("aarch64-linux"))
  (home-page "file:///home/engstrand/projects/ane-d")
  (synopsis "Inference daemon for the Apple M1 Neural Engine")
  (description "ane-d runs constant-weight matrix multiplies on the M1's
Neural Engine for local clients: weights packed from a mapped file at load,
input and output buffers shared with the client, everything unloaded when
idle.")
  (license #f))
