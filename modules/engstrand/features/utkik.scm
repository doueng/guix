(define-module (engstrand features utkik)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (gnu home services)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (guix gexp)
  #:export (feature-familiar-utkik))

(define (feature-familiar-utkik)
  (feature-package-set
   'familiar-utkik
   #:home-services
   (list (simple-service 'familiar-utkik-services home-shepherd-service-type
           (list (home-forkexec-service
                  'utkik
                  '("~/.local/bin/utkik" "serve")
                  "The Utkik decision inbox daemon and its SQLite event log."
                  #:respawn-delay 5
                  #:respawn-limit #~'(20 . 60)))))))
