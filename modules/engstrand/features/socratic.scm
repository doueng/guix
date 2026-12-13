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

;; Socratic (T266) on loopback, published on the tailnet at
;; https://asahi-guix.tailbf68ad.ts.net:8445/ . It runs as the user because
;; its tutor is Claude Code on the user's own login (~/.local/bin/claude).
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

;; A root one-shot: tailscaled denies `tailscale serve' to a non-operator
;; user, so as a Home service it failed at every login (T466). The proxy
;; needs no backend up, so it requires only tailscaled.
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
