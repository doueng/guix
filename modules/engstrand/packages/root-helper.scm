(define-module (engstrand packages root-helper)
  #:use-module (engstrand packages zig)
  #:use-module (engstrand packages zig-helpers)
  #:use-module (guix build-system zig)
  #:use-module (guix packages)
  #:use-module ((guix licenses) #:prefix license:))

(define-public root-helper
  (package
    (name "root-helper")
    (version "0.2.0")
    (source (repo-zig-source "desktop/build/root-helper" "root-helper-checkout"))
    (build-system zig-build-system)
    (arguments
     (list
      #:zig zig-0.17
      #:zig-build-target "aarch64-linux-musl"
      #:zig-release-type "safe"
      #:install-source? #f
      #:zig-build-flags (j313-handoff-flags)
      #:zig-test-flags (j313-handoff-flags)
      #:phases (zig-warm-cache-phases)))
    (supported-systems '("aarch64-linux"))
    (home-page "https://github.com/doueng/guix")
    (synopsis "The desktop's few root tasks, for one user, driven by events")
    (description
     "root-helper protects varv's controller from earlyoom, lets Guix builders
rank by size there, caps heavy jobs' memory in a cgroup, copies root-only
log lines for the user, snapshots dma-buf state, reboots with a one-shot auto-login and caps the battery's
charge, on requests from one user through a directory or a socket.")
    (license license:gpl3+)))
