(define-module (engstrand features bbh-web)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages tern)
  #:use-module (gnu home services)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:export (feature-familiar-bbh-web))

(define %bbh-super-service
  (simple-service 'familiar-bbh-super home-shepherd-service-type
    (list (shepherd-service
           (provision '(bbh-super))
           (documentation "The bbh super-agent controller, its SQLite store and the website.")
           (respawn? #t)
           (respawn-limit #~'(5 . 60))
           (respawn-delay 2)
           (start #~(lambda ()
                      (let ((home (getenv "HOME")))
                        ((make-forkexec-constructor
                          (list (string-append home "/.local/bin/bbh") "super" "serve")
                          #:environment-variables
                          (cons* (string-append "PATH=" home "/.guix-home/profile/bin"
                                                ":/run/current-system/profile/bin")
                                 (filter (lambda (variable)
                                           (not (string-prefix? "PATH=" variable)))
                                         (default-environment-variables)))
                          #:log-file (string-append home "/.local/state/bbh-super.log"))))))
           (stop #~(make-kill-destructor))))))

(define (bbh-emacs-service auto-start?)
  (simple-service 'familiar-bbh-emacs home-shepherd-service-type
    (list (shepherd-service
           (provision '(bbh-emacs))
           (documentation "The Emacs daemon bbh-super that hosts and shows the super-agent's sessions.")
           (auto-start? auto-start?)
           (respawn? #t)
           (start #~(lambda ()
                      (let ((home (getenv "HOME")))
                        ((make-forkexec-constructor
                          (list (string-append home "/.local/bin/emacs") "--fg-daemon=bbh-super")
                          #:environment-variables
                          (cons* (string-append "PATH=" home "/.guix-home/profile/bin"
                                                ":/run/current-system/profile/bin")
                                 (filter (lambda (variable)
                                           (not (string-prefix? "PATH=" variable)))
                                         (default-environment-variables)))
                          #:log-file (string-append home "/.local/state/bbh-emacs.log"))))))
           (stop #~(make-kill-destructor))))))

;; The headless session host (T258): Router and Worker sessions without
;; Emacs, for when Tern is the frontend (bbh.super.host).
(define (bbh-host-service auto-start?)
  (simple-service 'familiar-bbh-host home-shepherd-service-type
    (list (shepherd-service
           (provision '(bbh-host))
           (documentation "The headless host of the super-agent's Router and Worker sessions.")
           (auto-start? auto-start?)
           (respawn? #t)
           (respawn-limit #~'(5 . 60))
           (respawn-delay 2)
           (start #~(lambda ()
                      (let ((home (getenv "HOME")))
                        ((make-forkexec-constructor
                          (list (string-append home "/.local/bin/bbh") "super" "host")
                          #:environment-variables
                          (cons* (string-append "PATH=" home "/.guix-home/profile/bin"
                                                ":/run/current-system/profile/bin")
                                 (filter (lambda (variable)
                                           (not (string-prefix? "PATH=" variable)))
                                         (default-environment-variables)))
                          #:log-file (string-append home "/.local/state/bbh-host.log"))))))
           ;; Its shutdown hook ends its sessions, as ending the daemon ends its shells.
           (stop #~(make-kill-destructor))))))

;; FRONTEND, tern (the default) or emacs, is where bbh inbox, a
;; notification's click and Alt+Space i take you (~/.config/bbh/frontend, read by bbh.super.frontend), and which host
;; starts at login and on make switch: bbh-host or the bbh-super Emacs
;; daemon. Both services exist, so `bbh frontend emacs`, `herd stop
;; bbh-host` and `herd start bbh-emacs` roll back without a rebuild;
;; #:frontend 'emacs makes that last.
(define* (feature-familiar-bbh-web #:key (frontend 'tern))
  (unless (memq frontend '(emacs tern))
    (error "feature-familiar-bbh-web: #:frontend is emacs or tern, not" frontend))
  (feature-package-set
   'familiar-bbh-web
   #:home-packages (list tern)
   #:home-services
   (list %bbh-super-service
         (bbh-emacs-service (eq? frontend 'emacs))
         (bbh-host-service (eq? frontend 'tern))
         (simple-service 'familiar-bbh-frontend home-xdg-configuration-files-service-type
                         `(("bbh/frontend" ,(plain-file "bbh-frontend" (symbol->string frontend))))))))
