(define-module (engstrand packages snabb)
  #:use-module (engstrand packages assets)
  #:use-module (guix build-system trivial)
  #:use-module (guix gexp)
  #:use-module (guix packages))

;; snabb (T249), the Babashka replacement. It is built from its checkout,
;; like skal: its own guix.scm defines the package (a static aarch64 Zig
;; build), so the recipe lives with the code it builds.
(define-public snabb (checkout-package "snabb" (checkout-dir "SNABB_DIR" "snabb")))

;; bb as snabb (T256, stage 5): bin/bb, bin/snabb and bin/fbb are links to
;; snabb's binary. fbb is fastbb's old name, kept for one cycle. The
;; link is named bb, so its processes are called bb as Babashka's
;; were (earlyoom's prefer-regexp, obs and stale read that name).
(define-public snabb-bb
  (package
    (name "snabb-bb")
    (version (package-version snabb))
    (source #f)
    (build-system trivial-build-system)
    (arguments
     (list
      #:modules '((guix build utils))
      #:builder
      #~(begin
          (use-modules (guix build utils))
          (let ((bin (string-append #$output "/bin")))
            (mkdir-p bin)
            (symlink #$(file-append snabb "/bin/snabb") (string-append bin "/bb"))
            (symlink #$(file-append snabb "/bin/snabb") (string-append bin "/snabb"))
            (symlink #$(file-append snabb "/bin/snabb") (string-append bin "/fbb"))))))
    (supported-systems '("aarch64-linux"))
    (synopsis "The bb command, as snabb")
    (description "snabb-bb installs snabb as bb, the profile's only Clojure
scripting runtime.")
    (home-page "file:///home/engstrand/guix/desktop/build/snabb")
    (license #f)))

;; The bb that Home's profile and skal run. Babashka is off the profiles;
;; (engstrand packages babashka) stays only as the oracle of
;; snabb's own checks (T404: the builder and second-brain run snabb).
(define-public %bb snabb-bb)
