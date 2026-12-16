(define-module (engstrand features tailscale)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (engstrand packages tailscale)
  #:use-module (engstrand services tailscale)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (guix gexp)
  #:re-export (%tailscale-port
               %tailscale-service
               tailscale-service
               tailscale-one-shot)
  #:export (feature-familiar-tailscale))

(define %taildrop-receive-service
  (simple-service 'familiar-taildrop-receive home-shepherd-service-type
    (list (home-forkexec-service
           'taildrop-receive
           '("~/.local/bin/taildrop" "receive")
           "Move files sent over Taildrop into ~/Downloads/Taildrop and notify."
           #:requirement '(dbus)
           #:respawn-delay 5
           #:extra-path (list (file-append tailscale "/bin"))))))

(define %dns-fallback-service
  (simple-service 'familiar-dns-fallback home-shepherd-service-type
    (list (home-forkexec-service
           'dns-fallback
           '("~/.local/bin/dns-fallback" "run")
           "Pin DNS to Cloudflare while it answers, else use the network's; notify at each switch."
           #:requirement '(dbus)
           #:respawn-delay 5))))

(define (feature-familiar-tailscale)
  (feature-package-set
   'familiar-tailscale
   #:system-packages (list tailscale)
   #:system-services (list %tailscale-service)
   #:home-services (list %taildrop-receive-service %dns-fallback-service)))
