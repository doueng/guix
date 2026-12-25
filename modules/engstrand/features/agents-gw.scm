(define-module (engstrand features agents-gw)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (engstrand packages agents-gw)
  #:use-module (gnu home services)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (guix gexp)
  #:export (feature-familiar-agents-gw))

(define (feature-familiar-agents-gw)
  (feature-package-set
   'familiar-agents-gw
   #:home-packages (list agents-gw)
   #:home-services
   (list (simple-service 'familiar-agents-gw-services home-shepherd-service-type
           (list (home-forkexec-service
                  'agents-gw
                  (list (file-append agents-gw "/bin/agents-gw") "serve")
                  "The laptop's end of the Agents iPhone app, on UDP port 8449."
                  ;; serve exits at once until a phone is pinned (agents-gw
                  ;; keygen, then pair). 15 s between tries keeps it under the
                  ;; respawn limit that would disable it.
                  #:respawn-delay 15
                  #:respawn-limit #~'(20 . 60)
                  ;; For the helper, which runs varv's code: utkik is only here.
                  #:extra-path '("~/.local/bin")))))))
