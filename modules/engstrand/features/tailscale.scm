(define-module (engstrand features tailscale)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (engstrand packages tailscale)
  #:use-module (engstrand services tailscale)
  #:use-module (engstrand topology)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:re-export (%tailscale-port
               %tailscale-service
               tailscale-service
               tailscale-one-shot)
  #:export (feature-familiar-tailscale))

(define %tailscale-operator-service
  (simple-service 'familiar-tailscale-operator shepherd-root-service-type
    (list (tailscale-one-shot
           'tailscale-operator
           "Allow the desktop user to receive Taildrop files without root."
           "set" (string-append "--operator=" %user)))))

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
           #:respawn-delay 5
           #:extra-path '("~/.local/bin")))))

(define %tailscale-ssh-service
  (simple-service 'tailscale-ssh shepherd-root-service-type
    (list (tailscale-one-shot 'tailscale-ssh
                              "Turn on Tailscale SSH (tailscale set --ssh)."
                              "set" "--ssh"))))

(define* (tailscale-hardening-service #:key (ssh? #f))
  (simple-service 'tailscale-hardening shepherd-root-service-type
    (list (apply tailscale-one-shot 'tailscale-hardening
                 "Refuse subnet routes, exit-node use/advertising and the web client."
                 "set" "--accept-routes=false" "--advertise-exit-node=false"
                 "--exit-node=" "--webclient=false" "--advertise-routes="
                 (if ssh? '() '("--ssh=false"))))))

(define (feature-familiar-tailscale)
  (feature-package-set
   'familiar-tailscale
   #:system-packages (list tailscale)
   #:system-services (list %tailscale-service %tailscale-operator-service
                      (tailscale-hardening-service))
   #:home-services (list %taildrop-receive-service %dns-fallback-service)
   #:builder-packages (list tailscale)
   #:builder-services (list (tailscale-service #:port %tailscale-port #:firewall-mode #f)
                            %tailscale-ssh-service
                            (tailscale-hardening-service #:ssh? #t))))
