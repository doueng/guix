(define-module (engstrand features view)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:export (feature-familiar-view))

(define %view-service
  (simple-service 'familiar-view home-shepherd-service-type
    (list (home-forkexec-service
           'view
           '("~/.local/bin/view" "serve")
           "Serve live-reloading Markdown, Org and HTML pages on 127.0.0.1:7341."))))

(define (feature-familiar-view)
  (feature-package-set
   'familiar-view
   #:home-services (list %view-service)))
