(define-module (engstrand packages roder)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages zig)
  #:use-module (engstrand packages zig-helpers)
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
      #:phases
      #~(modify-phases #$(zig-warm-cache-phases)
          (add-after 'unpack 'add-virke
            (lambda _
              (mkdir-p "deps")
              (copy-recursively #$(local-file (virke-source-dir) "virke-src"
                                              #:recursive? #t
                                              #:select? keep-virke-file?)
                                "deps/virke"
                                #:log (%make-void-port "w")))))))
    (supported-systems '("aarch64-linux"))
    (home-page "https://github.com/doueng/guix")
    (synopsis "Key remapper and synthetic input daemon for the Apple M1 keyboard")
    (description
     "roder grabs the internal keyboard from evdev, applies remap.edn's
layers, tap-holds and per-application chords, writes the result to a uinput
keyboard, and types or clicks on request over a local socket.")
    (license license:gpl3+)))
