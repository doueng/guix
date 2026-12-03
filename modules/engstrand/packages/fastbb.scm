(define-module (engstrand packages fastbb)
  #:use-module (engstrand packages assets)
  #:use-module (guix build-system trivial)
  #:use-module (guix gexp)
  #:use-module (guix packages))

;; fastbb (T249), the Babashka replacement. It is built from its checkout,
;; like cljsh: its own guix.scm defines the package (a static aarch64 Zig
;; build), so the recipe lives with the code it builds.
(define-public fastbb (checkout-package "fastbb" (checkout-dir "FASTBB_DIR" "fastbb")))

;; bb as fastbb (T256, stage 5): bin/bb and bin/fbb are links to fastbb's
;; fbb. The link is named bb, so its processes are called bb as Babashka's
;; were (earlyoom's prefer-regexp, obs and stale read that name).
(define-public fastbb-bb
  (package
    (name "fastbb-bb")
    (version (package-version fastbb))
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
            (symlink #$(file-append fastbb "/bin/fbb") (string-append bin "/bb"))
            (symlink #$(file-append fastbb "/bin/fbb") (string-append bin "/fbb"))))))
    (supported-systems '("aarch64-linux"))
    (synopsis "bb that is fastbb")
    (description "fastbb-bb installs fastbb as bb, the profile's only Clojure
scripting runtime.")
    (home-page "file:///home/engstrand/guix/desktop/build/fastbb")
    (license #f)))

;; The bb that Home's profile and cljsh run. Babashka is off the profiles;
;; (engstrand packages babashka) stays only as the oracle of
;; fastbb's own checks and for the builder machine.
(define-public %bb fastbb-bb)
