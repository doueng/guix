(define-module (engstrand features obs)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (engstrand packages obs-sampler)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (guix gexp)
  #:export (feature-familiar-obs))

;; obs-sampler (desktop/build/obs-sampler, T465) samples memory, CPU, power and
;; temperature once a minute into ~/.local/state/obs/obs.db, for agents to
;; query with desktop/bin/obs (T243), and every five minutes runs obs alert,
;; which notifies about earlyoom's kills and crash-looping services.  It stays
;; resident (about 2 MB) and sleeps between samples, where a bash loop used to
;; start bb for each one.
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
