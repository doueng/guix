(define-module (engstrand packages tern)
  #:use-module (engstrand packages assets)
  #:use-module (guix packages))

;; Tern (T252), the editor bbh's frontend can be (T258). Built from its
;; checkout like fastbb: its guix.scm defines the package (a static aarch64
;; Zig build that embeds fastbb), so the recipe lives with the code.
(define %checkout (checkout-dir "TERN_DIR" "editor"))

(define-public tern
  (let ((recipe (string-append %checkout "/guix.scm")))
    (unless (file-exists? recipe)
      (error "tern: no package recipe; set TERN_DIR or check out Tern at" recipe))
    (let ((pkg (save-module-excursion
                (lambda ()
                  (set-current-module (make-fresh-user-module))
                  (primitive-load recipe)))))
      (unless (package? pkg)
        (error "tern: recipe did not end in a package:" recipe pkg))
      pkg)))
