(define-module (engstrand features builder-alert)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:export (feature-familiar-builder-alert))

(define %builder-alert-service
  (simple-service 'familiar-builder-alert home-shepherd-service-type
    (list (home-timer-service
           'builder-alert
           "23 * * * *"
           '("~/.local/bin/builder-prebuild" "alert" "--notify")
           "Notify when the builder's nightly prebuild failed or stopped."
           #:max-duration 120))))

(define (feature-familiar-builder-alert)
  (feature-package-set
   'familiar-builder-alert
   #:home-services (list %builder-alert-service)))
