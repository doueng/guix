(define-module (engstrand features obs)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (engstrand packages factd)
  #:use-module (engstrand packages obs-sampler)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (guix gexp)
  #:export (feature-familiar-obs))

(define %factd-service
  (simple-service 'familiar-factd home-shepherd-service-type
    (list (home-forkexec-service
           'factd
           (list (file-append factd "/bin/factd") "serve")
           "Single-writer mmap fact store daemon (virke.facts) under ~/.local/state/virke-facts."
           #:directory "~/.local/state/virke-facts"
           #:create-directory? #t))))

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
   #:home-packages (list obs-sampler factd)
   #:home-services (list %factd-service %obs-collector-service)))
