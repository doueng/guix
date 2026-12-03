(define-module (engstrand features second-brain)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:export (feature-familiar-second-brain))

(define %second-brain-push-service
  (simple-service 'familiar-second-brain-push home-shepherd-service-type
    (list (home-timer-service
           'second-brain-push
           "41 * * * *"
           '("~/.local/bin/second-brain-push" "chrome")
           "Push Chrome's bookmarks to the builder's second brain when they change."
           #:max-duration 300))))

(define (feature-familiar-second-brain)
  (feature-package-set
   'familiar-second-brain
   #:home-services (list %second-brain-push-service)))
