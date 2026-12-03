(define-module (engstrand packages tern)
  #:use-module (engstrand packages assets)
  #:use-module (guix build-system trivial)
  #:use-module (guix gexp)
  #:use-module (guix packages))

;; Tern (T252), the editor bbh's frontend can be (T258). Built from its
;; checkout like fastbb: its guix.scm defines the package (a static aarch64
;; Zig build that embeds fastbb), so the recipe lives with the code.
(define-public tern (checkout-package "tern" (checkout-dir "TERN_DIR" "editor")))

;; vi as Tern (T304): bin/vi links to tern, so vi opens Tern from any shell
;; or program. Home's profile comes first on PATH, ahead of the system's nvi
;; (%base-packages). Tern's restart finds itself through the link (argv[0]).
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
    (home-page "file:///home/engstrand/projects/editor")
    (license #f)))
