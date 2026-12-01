(define-module (engstrand features socratic)
  #:use-module (engstrand features packages)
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

(define %environment
  #~(let ((home (getenv "HOME")))
      (cons* (string-append "PATH=" home "/.local/bin:" home "/.guix-home/profile/bin"
                            ":/run/current-system/profile/bin")
             (string-append "SOCRATIC_DATA=" home "/.local/share/socratic")
             #$(string-append "SOCRATIC_PORT=" (number->string %port))
             (filter (lambda (variable)
                       (not (or (string-prefix? "PATH=" variable)
                                (string-prefix? "SOCRATIC_" variable))))
                     (default-environment-variables)))))

(define %socratic-service
  (simple-service 'familiar-socratic home-shepherd-service-type
    (list (shepherd-service
           (provision '(socratic))
           (documentation "Socratic, the tutor and flashcard app for the phone, on loopback.")
           (respawn? #t)
           (respawn-limit #~'(5 . 60))
           (respawn-delay 2)
           (start #~(lambda ()
                      (let* ((home (getenv "HOME"))
                             (data (string-append home "/.local/share/socratic")))
                        (unless (file-exists? data) (mkdir data))
                        ((make-forkexec-constructor
                          (list #$(file-append socratic "/bin/socratic"))
                          #:directory data
                          #:environment-variables #$%environment
                          #:log-file (string-append home "/.local/state/socratic.log"))))))
           (stop #~(make-kill-destructor)))
          (shepherd-service
           (provision '(socratic-serve))
           (requirement '(socratic))
           (one-shot? #t)
           (documentation "Publish Socratic on the tailnet over HTTPS (tailscale serve, never funnel).")
           (start #~(lambda _
                      (let loop ((tries 30))
                        (cond ((zero? (system* "/run/current-system/profile/bin/tailscale" "serve" "--bg"
                                               #$(string-append "--https=" (number->string %https-port))
                                               #$(string-append "http://127.0.0.1:" (number->string %port))))
                               #t)
                              ((> tries 1) (sleep 1) (loop (- tries 1)))
                              (else #f)))))))))

(define (feature-familiar-socratic)
  (feature-package-set
   'familiar-socratic
   #:home-services (list %socratic-service)))
