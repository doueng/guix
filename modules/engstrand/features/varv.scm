(define-module (engstrand features varv)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (gnu home services)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (guix gexp)
  #:export (feature-familiar-varv))

(define (feature-familiar-varv)
  (feature-package-set
   'familiar-varv
   #:home-services
   (list (simple-service 'familiar-varv-services home-shepherd-service-type
           (list (home-forkexec-service
                  'varv-super
                  '("~/.local/bin/varv" "super" "serve")
                  "The varv super-agent controller, its SQLite store and the website."
                  #:respawn-delay 5
                  #:respawn-limit #~'(20 . 60))
                 (home-forkexec-service
                  'varv-host
                  '("~/.local/bin/varv" "super" "host")
                  "The host of the super-agent's Router and Worker sessions."))))))
