(define-module (engstrand features system-design-prep)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:export (feature-familiar-system-design-prep))

(define %system-design-prep-service
  (simple-service 'familiar-system-design-prep home-shepherd-service-type
    (list (home-forkexec-service
           'system-design-prep
           '("~/.guix-home/profile/bin/python3"
             "-m" "http.server" "8790" "--bind" "127.0.0.1"
             "--directory" "~/projects/system-design-prep/app")
           "The system design prep flashcard PWA, published to the tailnet."
           #:extra-env '(("PYTHONUNBUFFERED" . "1"))))))

(define (feature-familiar-system-design-prep)
  (feature-package-set
   'familiar-system-design-prep
   #:home-services (list %system-design-prep-service)))
