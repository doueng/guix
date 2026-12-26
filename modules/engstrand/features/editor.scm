(define-module (engstrand features editor)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages tern)
  #:use-module (gnu home services)
  #:use-module (gnu packages)
  #:use-module (gnu services)
  #:export (feature-familiar-editor))

(define %editor-env-service
  (simple-service 'familiar-editor-env home-environment-variables-service-type
    '(("EDITOR" . "tern")
      ("VISUAL" . "tern"))))

(define (feature-familiar-editor)
  (feature-package-set
   'familiar-editor
   #:home-packages (list tern tern-vi (specification->package "parinfer-rust-emacs"))
   #:home-services (list %editor-env-service)))
