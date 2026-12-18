(define-module (engstrand features jj-tidy)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:export (feature-familiar-jj-tidy))

(define %jj-tidy-service
  (simple-service 'familiar-jj-tidy home-shepherd-service-type
    (list (home-timer-service
           'jj-tidy
           "17 9 * * *"
           '("~/.local/bin/jj-tidy" "--notify")
           "Dry-run jj-tidy over every jj repo; notify when something new needs a look."
           #:max-duration 900
           #:extra-path '("~/.local/bin")))))

(define (feature-familiar-jj-tidy)
  (feature-package-set
   'familiar-jj-tidy
   #:home-services (list %jj-tidy-service)))
