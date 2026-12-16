(define-module (engstrand packages snabb)
  #:use-module (engstrand packages assets)
  #:use-module (guix build-system trivial)
  #:use-module (guix gexp)
  #:use-module (guix packages))

(define-public snabb (checkout-package "snabb" (checkout-dir "SNABB_DIR" "snabb")))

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
            (symlink #$(file-append snabb "/bin/snabb") (string-append bin "/snabb"))))))
    (supported-systems '("aarch64-linux"))
    (synopsis "The bb command, as snabb")
    (description "snabb-bb installs snabb as bb, the profile's only Clojure
scripting runtime.")
    (home-page "file:///home/engstrand/guix/desktop/build/snabb")
    (license #f)))

(define-public %bb snabb-bb)
