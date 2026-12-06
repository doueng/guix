(define-module (engstrand features editor)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages tern)
  #:use-module (gnu packages)
  #:export (feature-familiar-editor))

;; Tern (T252) is the editor: EDITOR and VISUAL (features/dotfiles.scm), and
;; varv's frontend (T258). vi is Tern too (T304). parinfer-rust-emacs stays
;; without Emacs: its parinfer-rust binary runs make lint's parinfer step (T303).
(define (feature-familiar-editor)
  (feature-package-set
   'familiar-editor
   #:home-packages (list tern tern-vi (specification->package "parinfer-rust-emacs"))))
