(define-module (engstrand features system-design-prep)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features tailscale)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:export (feature-familiar-system-design-prep))

;; `tailscale serve` requires root for filesystem targets.
(define %system-design-prep-service
  (simple-service 'familiar-system-design-prep shepherd-root-service-type
    (list (tailscale-one-shot
           'system-design-prep-serve
           "Serve the system design prep PWA on the tailnet over HTTPS (port 8444)."
           "serve" "--bg" "--https=8444"
           "/home/engstrand/projects/system-design-prep/app"))))

(define (feature-familiar-system-design-prep)
  (feature-package-set
   'familiar-system-design-prep
   #:system-services (list %system-design-prep-service)))
