(define-module (engstrand features bbh)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (gnu home services)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:export (feature-familiar-bbh))

;; bbh's super-agent: the controller, and the host of its Router and Worker
;; sessions (T258). Tern's bbh module shows them (features/editor.scm).
(define (feature-familiar-bbh)
  (feature-package-set
   'familiar-bbh
   #:home-services
   (list (simple-service 'familiar-bbh-services home-shepherd-service-type
           (list (home-forkexec-service
                  'bbh-super
                  '("~/.local/bin/bbh" "super" "serve")
                  "The bbh super-agent controller, its SQLite store and the website.")
                 (home-forkexec-service
                  'bbh-host
                  '("~/.local/bin/bbh" "super" "host")
                  "The host of the super-agent's Router and Worker sessions."))))))
