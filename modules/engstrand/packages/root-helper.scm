(define-module (engstrand packages root-helper)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages zig)
  #:use-module (guix build-system zig)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module ((guix licenses) #:prefix license:))

;; The root helper (T322, T465), from desktop/build/root-helper as a static
;; aarch64 musl binary. What the build reads, so a change to its test or
;; README rebuilds nothing.
(define %root-helper-dir (string-append %repo-dir "/desktop/build/root-helper"))

(define (source-file? file stat)
  (or (string=? file %root-helper-dir)
      (let ((rel (string-drop file (+ 1 (string-length %root-helper-dir)))))
        (and (member (car (string-split rel #\/)) '("build.zig" "src"))
             (not (member (basename file) '(".zig-cache" "zig-out")))))))

(define-public root-helper
  (package
    (name "root-helper")
    (version "0.2.0")
    (source (local-file %root-helper-dir "root-helper-checkout"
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
          ;; zig-build-system points Zig at glibc; the helper links Zig's own musl.
          (add-after 'configure 'use-zig-musl
            (lambda _ (unsetenv "ZIG_LIBC")))
          ;; Zig's build runner, compiled once, instead of 150 s per build.
          (add-after 'configure 'warm-zig-cache
            (lambda _
              (copy-recursively #$zig-cache "/tmp/zig-cache" #:log (%make-void-port "w"))
              (for-each make-file-writable (find-files "/tmp/zig-cache" #:directories? #t)))))))
    (supported-systems '("aarch64-linux"))
    (home-page "https://github.com/doueng/guix")
    (synopsis "The desktop's few root tasks, for one user, driven by events")
    (description
     "root-helper protects varv's controller from earlyoom, caps heavy jobs'
memory in a cgroup, copies root-only log lines for the user, snapshots
dma-buf state, reboots with a one-shot auto-login and caps the battery's
charge, on requests from one user through a directory or a socket.")
    (license license:gpl3+)))
