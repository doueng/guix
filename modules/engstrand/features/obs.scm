(define-module (engstrand features obs)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:export (feature-familiar-obs))

;; desktop/bin/obs samples memory, CPU, power and temperature once a minute
;; into ~/.local/state/obs/obs.db, for agents to query (T243), and every five
;; minutes notifies about earlyoom's kills and crash-looping services (obs
;; alert).  A bash loop of about 3 MB starts each bb, so no bb stays resident
;; (one would hold about 25 MB), and it writes nothing to shepherd.log, where
;; a Shepherd timer logs three lines a minute.
(define %obs-loop
  (string-append
   "n=0; while :; do "
   "timeout 50 \"$HOME/.local/bin/obs\" collect; "
   "if [ $((n % 5)) = 0 ]; then timeout 50 \"$HOME/.local/bin/obs\" alert >/dev/null; fi; "
   "n=$((n + 1)); sleep $((60 - $(date +%s) % 60)); done"))

(define %obs-collector-service
  (simple-service 'familiar-obs-collector home-shepherd-service-type
    (list (home-forkexec-service
           'obs-collector
           (list "/run/current-system/profile/bin/bash" "-c" %obs-loop)
           "Sample the machine once a minute into ~/.local/state/obs/obs.db, and alert every five minutes."))))

(define (feature-familiar-obs)
  (feature-package-set
   'familiar-obs
   #:home-services (list %obs-collector-service)))
