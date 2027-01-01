(define-module (engstrand features agy-view)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (engstrand features tailscale)
  #:use-module (engstrand packages agy-view)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:export (feature-familiar-agy-view))

(define %port 8768)
(define %https-port 8447)

(define %agy-view-service
  (simple-service 'familiar-agy-view home-shepherd-service-type
    (list (home-forkexec-service
           'agy-view
           (list (file-append agy-view "/bin/agy-view"))
           "ACP-based phone web view for the local agy harness, on loopback."
           #:directory "~"
           #:extra-path '("~/.guix-home/profile/bin" "~/.local/bin")
           #:extra-env `(("AGY_VIEW_PORT" . ,(number->string %port)))
           #:strip-prefixes '("AGY_VIEW_")))))

;; tailscaled denies `tailscale serve` to non-operator users, so run as root.
(define %agy-view-serve-service
  (simple-service 'familiar-agy-view-serve shepherd-root-service-type
    (list (tailscale-one-shot
           'agy-view-serve
           "Publish agy-view on the tailnet over HTTPS (tailscale serve, never funnel)."
           "serve" "--bg"
           (string-append "--https=" (number->string %https-port))
           (string-append "http://127.0.0.1:" (number->string %port))))))

(define (feature-familiar-agy-view)
  (feature-package-set
   'familiar-agy-view
   #:home-services (list %agy-view-service)
   #:system-services (list %agy-view-serve-service)))
