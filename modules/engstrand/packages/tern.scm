(define-module (engstrand packages tern)
  #:use-module (engstrand packages assets)
  #:use-module (guix build-system trivial)
  #:use-module (guix gexp)
  #:use-module (guix packages))

(define-public tern (checkout-package "tern" (checkout-dir "TERN_DIR" "tern")))

(define-public tern-vi
  (package
    (name "tern-vi")
    (version (package-version tern))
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
            (symlink #$(file-append tern "/bin/tern") (string-append bin "/vi"))))))
    (supported-systems '("aarch64-linux"))
    (synopsis "vi that is Tern")
    (description "tern-vi installs Tern as vi.")
    (home-page "file:///home/engstrand/projects/tern")
    (license #f)))
