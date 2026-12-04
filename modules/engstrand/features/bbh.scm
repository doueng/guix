(define-module (engstrand features bbh)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (gnu home services)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (guix gexp)
  #:export (feature-familiar-bbh))

;; bbh's super-agent: the controller, and the host of its Router and Worker
;; sessions (T258). Tern's bbh module shows them (features/editor.scm).
(define (feature-familiar-bbh)
  (feature-package-set
   'familiar-bbh
   #:home-services
   (list (simple-service 'familiar-bbh-services home-shepherd-service-type
           (list (home-forkexec-service
                  'bbh-super
                  '("~/.local/bin/bbh" "super" "serve")
                  "The bbh super-agent controller, its SQLite store and the website."
                  ;; A crash loop retries every 5 s and is never disabled, since
                  ;; the whole agent system stops with it; a start waits for or
                  ;; takes over the old holder's lock (bbh.super.lock).
                  #:respawn-delay 5
                  #:respawn-limit #~'(20 . 60))
                 (home-forkexec-service
                  'bbh-host
                  '("~/.local/bin/bbh" "super" "host")
                  "The host of the super-agent's Router and Worker sessions."))))))
