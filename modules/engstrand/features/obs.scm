(define-module (engstrand features obs)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (gnu home services admin)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:export (feature-familiar-obs))

;; desktop/bin/obs samples memory, CPU, power and temperature once a minute
;; into ~/.local/state/obs/obs.db, for agents to query (T243). A timer holds no
;; memory between samples; a resident bb would hold about 25 MB.
(define %obs-collector-service
  (simple-service 'familiar-obs-collector home-shepherd-service-type
    (list (home-timer-service
           'obs-collector
           "* * * * *"
           '("~/.local/bin/obs" "collect")
           "Sample the machine once a minute into ~/.local/state/obs/obs.db."
           #:max-duration 50))))

(define (feature-familiar-obs)
  (feature-package-set
   'familiar-obs
   #:home-services
   (list %obs-collector-service
         ;; Home Shepherd logs grew unrotated (wireplumber.log reached 315 MB):
         ;; rotate every Home service's log weekly, compressed, as the system does.
         (service home-log-rotation-service-type))))
