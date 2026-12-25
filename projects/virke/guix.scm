(use-modules (guix packages)
             (guix gexp)
             (guix build-system zig)
             ((guix licenses) #:prefix license:))

(define %source-dir (dirname (current-filename)))

(define zig-0.17 (primitive-load (string-append %source-dir "/zig.scm")))

(define (source-file? file stat)
  (not (member (basename file) '(".zig-cache" "zig-out" ".jj" ".git"))))

(package
  (name "virke")
  (version "0.2.0")
  (source (local-file %source-dir "virke-checkout" #:recursive? #t #:select? source-file?))
  (build-system zig-build-system)
  (arguments
   (list
    #:zig zig-0.17
    #:zig-release-type "safe"
    #:zig-test-flags #~(list "--release=safe")
    #:install-source? #t
    #:phases
    #~(modify-phases %standard-phases
        (add-after 'configure 'use-zig-musl
          (lambda _ (unsetenv "ZIG_LIBC"))))))
  (supported-systems '("aarch64-linux"))
  (home-page "https://github.com/doueng/virke")
  (synopsis "Zig modules shared by snabb, Tern, segel, skal and roder")
  (description "virke is one Zig package with a module per body of shared code;
sys wraps the Linux system calls Zig 0.16 took out of std.posix.")
  (license license:expat))
