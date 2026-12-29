(define-module (engstrand features utkik)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (engstrand packages antigravity-cli)
  #:use-module (gnu home services)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (guix gexp)
  #:export (feature-familiar-utkik))

(define (feature-familiar-utkik)
  (feature-package-set
   'familiar-utkik
   #:home-services
   (list (simple-service 'familiar-utkik-services home-shepherd-service-type
           (list ;; agy exits at once when it is signed out or another shared
                 ;; server holds its lock. Both pass, so 30 s between tries
                 ;; keeps it under the respawn limit that would disable it.
                 (home-forkexec-service
                  'agy-server
                  (list (file-append antigravity-cli "/bin/agy") "server" "run")
                  "The shared local Antigravity CLI server and its ConversationService."
                  #:respawn-delay 30
                  #:extra-path '("~/.local/bin"))
                 (home-timer-service
                  'dedup-gc
                  "0 9 * * 1"
                  '("~/.local/bin/dedup-scan" "--limit" "1")
                  "Weekly #2861 duplicate-mechanism scan."
                  #:max-duration 120))))))
