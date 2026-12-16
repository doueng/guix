(define-module (engstrand packages roder)
  #:use-module (engstrand packages zig)
  #:use-module (engstrand packages zig-helpers)
  #:use-module (guix build-system zig)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module ((guix licenses) #:prefix license:))

;; roder (T259), the M1's key remapper and synthetic input, built from
;; desktop/build/roder as a static aarch64 musl binary.
(define-public roder
  (package
    (name "roder")
    (version "0.1.0")
    (source (repo-zig-source "desktop/build/roder" "roder-checkout"
                             '("build.zig" "build.zig.zon" "src")))
    (build-system zig-build-system)
    (arguments
     (list
      #:zig zig-0.17
      #:zig-build-target "aarch64-linux-musl"
      #:zig-release-type "safe"
      #:install-source? #f
      #:zig-build-flags #~(list "-Dcpu=apple_m1")
      #:phases (zig-warm-cache-phases)))
    (supported-systems '("aarch64-linux"))
    (home-page "https://github.com/doueng/guix")
    (synopsis "Key remapper and synthetic input daemon for the Apple M1 keyboard")
    (description
     "roder grabs the internal keyboard from evdev, applies remap.edn's
layers, tap-holds and per-application chords, writes the result to a uinput
keyboard, and types or clicks on request over a local socket.")
    (license license:gpl3+)))
