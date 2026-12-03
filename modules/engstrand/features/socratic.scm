(define-module (engstrand features socratic)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (engstrand features tailscale)
  #:use-module (engstrand packages socratic)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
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
           #:strip-prefixes '("SOCRATIC_"))
          (tailscale-one-shot
           'socratic-serve
           "Publish Socratic on the tailnet over HTTPS (tailscale serve, never funnel)."
           #:requirement '(socratic)
           "serve" "--bg"
           (string-append "--https=" (number->string %https-port))
           (string-append "http://127.0.0.1:" (number->string %port))))))

(define (feature-familiar-socratic)
  (feature-package-set
   'familiar-socratic
   #:home-services (list %socratic-service)))
