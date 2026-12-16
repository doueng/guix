(define-module (engstrand features disk)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:export (feature-familiar-disk))

(define %disk-prune-service
  (simple-service 'familiar-disk-prune home-shepherd-service-type
    (list (home-timer-service
           'disk-prune
           "41 12 * * *"
           '("~/.local/bin/disk-prune")
           "Free Zig caches, idle caches and checkouts, and old Home and Guix generations."
           #:max-duration 1800))))

(define (feature-familiar-disk)
  (feature-package-set
   'familiar-disk
   #:home-services (list %disk-prune-service)))
