(define-module (engstrand features socratic)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (engstrand features tailscale)
  #:use-module (engstrand packages socratic)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:export (feature-familiar-socratic))

(define %port 8796)
(define %https-port 8445)

(define %socratic-service
  (simple-service 'familiar-socratic home-shepherd-service-type
    (list (home-forkexec-service
           'socratic
           (list (file-append socratic "/bin/socratic"))
           "Socratic, the tutor and flashcard app for the phone, on loopback."
           #:directory "~/.local/share/socratic"
           #:create-directory? #t
           #:extra-path '("~/.local/bin")
           #:extra-env `(("SOCRATIC_DATA" . "~/.local/share/socratic")
                         ("SOCRATIC_PORT" . ,(number->string %port)))
           #:strip-prefixes '("SOCRATIC_")))))

;; tailscaled denies `tailscale serve` to non-operator users, so run as root.
(define %socratic-serve-service
  (simple-service 'familiar-socratic-serve shepherd-root-service-type
    (list (tailscale-one-shot
           'socratic-serve
           "Publish Socratic on the tailnet over HTTPS (tailscale serve, never funnel)."
           "serve" "--bg"
           (string-append "--https=" (number->string %https-port))
           (string-append "http://127.0.0.1:" (number->string %port))))))

(define (feature-familiar-socratic)
  (feature-package-set
   'familiar-socratic
   #:home-services (list %socratic-service)
   #:system-services (list %socratic-serve-service)))
