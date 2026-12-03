(define-module (engstrand packages tern)
  #:use-module (engstrand packages assets))

;; Tern (T252), the editor bbh's frontend can be (T258). Built from its
;; checkout like fastbb: its guix.scm defines the package (a static aarch64
;; Zig build that embeds fastbb), so the recipe lives with the code.
(define-public tern (checkout-package "tern" (checkout-dir "TERN_DIR" "editor")))
