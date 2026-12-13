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
           ;; T463: every push builds. Lands a pin bump when a sibling's line
           ;; moved, pushes the line's tip when it is new (guix-builder's hook
           ;; builds it at once) and tells a failure or a recovery.
          (home-timer-service
           'builder-ci
           "*/10 * * * *"
           '("~/.local/bin/builder-prebuild" "ci-push")
           "Pin sibling repos whose line moved (checkouts bump --land), push the line's newest commit to guix-builder, which builds it at once, and notify when its build fails or recovers."
           #:max-duration 300))))

(define (feature-familiar-builder-alert)
  (feature-package-set
   'familiar-builder-alert
   #:home-services (list %builder-alert-service)))
