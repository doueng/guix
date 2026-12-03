(define-module (engstrand features editor)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages tern)
  #:export (feature-familiar-editor))

;; Tern (T252) is the editor: EDITOR and VISUAL (features/dotfiles.scm), and
;; bbh's frontend (T258).
(define (feature-familiar-editor)
  (feature-package-set
   'familiar-editor
   #:home-packages (list tern)))
