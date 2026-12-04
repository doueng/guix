(define-module (engstrand packages keyway)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages zig)
  #:use-module (guix build-system zig)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module ((guix licenses) #:prefix license:))

;; keyway (T259), the M1's key remapper and synthetic input, built from
;; desktop/build/keyway as a static aarch64 musl binary.
(define (source-file? file stat)
  (not (member (basename file) '(".zig-cache" "zig-out"))))

(define-public keyway
  (package
    (name "keyway")
    (version "0.1.0")
    (source (local-file (string-append %repo-dir "/desktop/build/keyway") "keyway-checkout"
                        #:recursive? #t
                        #:select? source-file?))
    (build-system zig-build-system)
    (arguments
     (list
      #:zig zig-0.17
      #:zig-build-target "aarch64-linux-musl"
      #:zig-release-type "safe"
      #:install-source? #f
      #:zig-build-flags #~(list "-Dcpu=apple_m1")
      #:phases
      #~(modify-phases %standard-phases
          ;; zig-build-system points Zig at glibc; keyway links Zig's own musl.
          (add-after 'configure 'use-zig-musl
            (lambda _ (unsetenv "ZIG_LIBC"))))))
    (supported-systems '("aarch64-linux"))
    (home-page "https://github.com/doueng/guix")
    (synopsis "Key remapper and synthetic input daemon for the Apple M1 keyboard")
    (description
     "keyway grabs the internal keyboard from evdev, applies remap.edn's
layers, tap-holds and per-application chords, writes the result to a uinput
keyboard, and types or clicks on request over a local socket.")
    (license license:gpl3+)))
