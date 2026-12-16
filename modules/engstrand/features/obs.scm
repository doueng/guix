(define-module (engstrand features obs)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (engstrand packages obs-sampler)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (guix gexp)
  #:export (feature-familiar-obs))

(define %obs-collector-service
  (simple-service 'familiar-obs-collector home-shepherd-service-type
    (list (home-forkexec-service
           'obs-collector
           (list (file-append obs-sampler "/bin/obs-sampler")
                 "--db" "~/.local/state/obs/obs.db"
                 "--alert" "~/.local/bin/obs")
           "Sample the machine once a minute into ~/.local/state/obs/obs.db, and alert every five minutes."
           #:directory "~/.local/state/obs"
           #:create-directory? #t))))

(define (feature-familiar-obs)
  (feature-package-set
   'familiar-obs
   #:home-packages (list obs-sampler)
   #:home-services (list %obs-collector-service)))
