(define-module (engstrand features varv)
  #:use-module (engstrand asahi touchid)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (engstrand features tailscale)
  #:use-module (engstrand packages root-helper)
  #:use-module (gnu home services)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:export (feature-familiar-varv))

(define %varv-web-serve-service
  (simple-service 'familiar-varv-web-serve shepherd-root-service-type
    (list (tailscale-one-shot
           'varv-web-serve
           "Publish varv web on the tailnet over HTTPS (tailscale serve, never funnel)."
           "serve" "--bg" "--https=8443" "http://127.0.0.1:8766"))))

(define %root-helper-service
  (simple-service 'familiar-root-helper shepherd-root-service-type
    (list (shepherd-service
           (provision '(root-helper))
           (requirement '(user-processes))
           (documentation "Protect varv's controller and Router from earlyoom, cap heavy jobs' memory, and copy offload, DNS and earlyoom log lines for the user.")
           (start #~(make-forkexec-constructor
                     (list #$(file-append root-helper "/bin/root-helper")
                           "--user" "engstrand"
                           #$@(if (biogate?)
                                  '("--biogate-pubkey" "/run/biogate/pubkey")
                                  '()))
                     #:log-file "/var/log/root-helper.log"))
           (stop #~(make-kill-destructor))
           (respawn? #t)))))

(define (feature-familiar-varv)
  (feature-package-set
   'familiar-varv
   #:system-services (list %root-helper-service %varv-web-serve-service)
   #:home-services
   (list (simple-service 'familiar-varv-services home-shepherd-service-type
           (list (home-forkexec-service
                  'varv-super
                  '("~/.local/bin/varv" "super" "serve")
                  "The varv super-agent controller, its SQLite store and the website."
                  #:respawn-delay 5
                  #:respawn-limit #~'(20 . 60))
                 (home-forkexec-service
                  'varv-host
                  '("~/.local/bin/varv" "super" "host")
                  "The host of the super-agent's Router and Worker sessions."))))
   #:stow-configs '("varv")))
