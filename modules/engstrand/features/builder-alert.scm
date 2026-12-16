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
           "Notify when the builder's prebuild has failed for 3 hours, stopped, or the builder is unreachable for 2; push the line's newest commit for the nightly when the last one failed or is a day old."
           #:max-duration 300)
          (home-forkexec-service
           'builder-ci
           '("~/.local/bin/builder-prebuild" "watch")
           "Watch ~/guix and sibling repo op_heads, debounce quiet periods, push live sibling pins to guix-builder without committing to master, and notify when builds fail or recover."))))

(define (feature-familiar-builder-alert)
  (feature-package-set
   'familiar-builder-alert
   #:home-services (list %builder-alert-service)))
