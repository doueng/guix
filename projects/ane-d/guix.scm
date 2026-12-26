(use-modules (guix packages)
             (guix gexp)
             (guix build-system zig)
             ((guix licenses) #:prefix license:))

(define %source-dir (dirname (current-filename)))
(define %snabb-dir (or (getenv "SNABB_DIR") (string-append (dirname %source-dir) "/snabb")))
(define zig-0.17 (primitive-load (string-append %snabb-dir "/zig.scm")))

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
    #:tests? #f
    #:phases
    #~(modify-phases %standard-phases
        (add-after 'configure 'use-zig-musl
          (lambda _ (unsetenv "ZIG_LIBC"))))))
  (supported-systems '("aarch64-linux"))
  (home-page "file:///home/engstrand/projects/ane-d")
  (synopsis "Inference daemon for the Apple M1 Neural Engine")
  (description "ane-d runs constant-weight matrix multiplies on the M1's
Neural Engine for local clients: weights packed from a mapped file at load,
input and output buffers shared with the client, everything unloaded when
idle.")
  (license #f))
