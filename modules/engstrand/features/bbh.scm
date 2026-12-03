(define-module (engstrand features bbh)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (engstrand packages tern)
  #:use-module (gnu home services)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (guix gexp)
  #:export (feature-familiar-bbh))

;; FRONTEND, tern (the default) or emacs, is where bbh inbox, a
;; notification's click and Alt+Space i take you (~/.config/bbh/frontend, read by
;; bbh.super.frontend), and which host starts at login and on make switch:
;; bbh-host or the bbh-super Emacs daemon. Both services exist, so `bbh frontend
;; emacs`, `herd stop bbh-host` and `herd start bbh-emacs` roll back without a
;; rebuild; #:frontend 'emacs makes that last.
(define* (feature-familiar-bbh #:key (frontend 'tern))
  (unless (memq frontend '(emacs tern))
    (error "feature-familiar-bbh: #:frontend is emacs or tern, not" frontend))
  (feature-package-set
   'familiar-bbh
   #:home-packages (list tern)
   #:home-services
   (list (simple-service 'familiar-bbh-services home-shepherd-service-type
           (list (home-forkexec-service
                  'bbh-super
                  '("~/.local/bin/bbh" "super" "serve")
                  "The bbh super-agent controller, its SQLite store and the website.")
                 (home-forkexec-service
                  'bbh-emacs
                  '("~/.local/bin/emacs" "--fg-daemon=bbh-super")
                  "The Emacs daemon bbh-super that hosts and shows the super-agent's sessions."
                  #:auto-start? (eq? frontend 'emacs))
                 ;; The headless session host (T258): Router and Worker sessions without
                 ;; Emacs, for when Tern is the frontend (bbh.super.host).
                 (home-forkexec-service
                  'bbh-host
                  '("~/.local/bin/bbh" "super" "host")
                  "The headless host of the super-agent's Router and Worker sessions."
                  #:auto-start? (eq? frontend 'tern))))
         (simple-service 'familiar-bbh-frontend home-xdg-configuration-files-service-type
                         `(("bbh/frontend" ,(plain-file "bbh-frontend" (symbol->string frontend))))))))
