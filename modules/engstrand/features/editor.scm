(define-module (engstrand features editor)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages tern)
  #:use-module (gnu packages)
  #:export (feature-familiar-editor))

(define (feature-familiar-editor)
  (feature-package-set
   'familiar-editor
   #:home-packages (list tern tern-vi (specification->package "parinfer-rust-emacs"))))
