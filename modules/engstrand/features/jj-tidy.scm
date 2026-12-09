(define-module (engstrand features jj-tidy)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:export (feature-familiar-jj-tidy))

;; A daily dry run of jj-tidy (T387) over ~/guix and ~/projects, skipping
;; repos without a git remote: it changes nothing, and notifies only when an
;; action or a flag is new since the last run. jj-tidy --all shows them; jj-tidy --apply applies after asking.
(define %jj-tidy-service
  (simple-service 'familiar-jj-tidy home-shepherd-service-type
    (list (home-timer-service
           'jj-tidy
           "17 9 * * *"
           '("~/.local/bin/jj-tidy" "--notify")
           "Dry-run jj-tidy over every jj repo; notify when something new needs a look."
           #:max-duration 900))))

(define (feature-familiar-jj-tidy)
  (feature-package-set
   'familiar-jj-tidy
   #:home-services (list %jj-tidy-service)))
