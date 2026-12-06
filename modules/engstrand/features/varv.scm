(define-module (engstrand features varv)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (gnu home services)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (guix gexp)
  #:export (feature-familiar-varv))

;; varv's super-agent: the controller, and the host of its Router and Worker
;; sessions (T258). Tern's varv module shows them (features/editor.scm).
(define (feature-familiar-varv)
  (feature-package-set
   'familiar-varv
   #:home-services
   (list (simple-service 'familiar-varv-services home-shepherd-service-type
           (list (home-forkexec-service
                  'varv-super
                  '("~/.local/bin/varv" "super" "serve")
                  "The varv super-agent controller, its SQLite store and the website."
                  ;; A crash loop retries every 5 s and is never disabled, since
                  ;; the whole agent system stops with it; a start waits for or
                  ;; takes over the old holder's lock (varv.super.lock).
                  ;; bbh-super, its old name: the running bbh-super is
                  ;; replaced when the migration stops it (desktop/build/varv/migrate.bb).
                  #:aliases '(bbh-super)
                  #:respawn-delay 5
                  #:respawn-limit #~'(20 . 60))
                 (home-forkexec-service
                  'varv-host
                  '("~/.local/bin/varv" "super" "host")
                  "The host of the super-agent's Router and Worker sessions."
                  #:aliases '(bbh-host)))))))
