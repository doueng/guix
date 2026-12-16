(define-module (engstrand features tailscale)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (engstrand packages tailscale)
  #:use-module (gnu packages base)
  #:use-module (gnu packages dns)
  #:use-module (gnu packages linux)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:use-module (ice-9 match)
  #:export (feature-familiar-tailscale %tailscale-port %tailscale-service tailscale-service tailscale-one-shot))

;; WireGuard's UDP port on both machines.  The builder's nftables.conf and the
;; laptop's firewall-ipv{4,6}.rules (system/) admit it by number.
(define %tailscale-port 41641)

(define* (tailscale-service #:key port (firewall-mode "iptables"))
  "Return the tailscaled service.  PORT pins the WireGuard UDP port; without it
tailscaled picks a random one, which a host firewall that admits only that port
then never opens (T384).  FIREWALL-MODE sets TS_DEBUG_FIREWALL_MODE (default
\"iptables\" for the Asahi kernel; pass #f on hosts running nftables)."
  (simple-service 'familiar-tailscale shepherd-root-service-type
    (list (shepherd-service
           (provision '(tailscaled))
           (requirement '(networking))
           (documentation "Run the Tailscale daemon.")
           (start #~(lambda args
                      (unless (file-exists? "/var/run/tailscale")
                        (mkdir "/var/run/tailscale" #o755))
                      (apply (make-forkexec-constructor
                              (list #$(file-append tailscale "/bin/tailscaled")
                                    "--state=/var/lib/tailscale.state"
                                    ;; Without it serve fails every TLS handshake: tailscaled derives the cert dir only from a
                                    ;; state file inside a directory named tailscale.
                                    "--statedir=/var/lib/tailscale"
                                    #$@(if port (list (string-append "--port=" (number->string port))) '()))
                              ;; Without resolvconf on PATH, tailscaled overwrites
                              ;; /etc/resolv.conf directly; openresolv then refuses
                              ;; NetworkManager's DNS for every new network.  Tailscale
                              ;; SSH finds the login shell with getent; without it the
                              ;; session is a bare /bin/sh with a Debian PATH.
                              #:environment-variables
                              (append
                               '#$(if firewall-mode
                                      (list (string-append "TS_DEBUG_FIREWALL_MODE=" firewall-mode))
                                      '())
                               (cons (string-append "PATH=" #$(file-append iptables "/sbin")
                                                    ":" #$(file-append openresolv "/sbin")
                                                    ":" #$(file-append glibc "/bin")
                                                    ":" (or (getenv "PATH") ""))
                                     (filter (lambda (variable)
                                               (not (string-prefix? "PATH=" variable)))
                                             (default-environment-variables))))
                              #:log-file "/var/log/tailscaled.log")
                             args)))
           (stop #~(make-kill-destructor))))))

(define %tailscale-service (tailscale-service #:port %tailscale-port))

(define (tailscale-one-shot name documentation . arguments)
  "Return a one-shot Shepherd service NAME that runs `tailscale ARGUMENTS...'
once tailscaled answers, for settings such as `set --ssh' or `serve' that
tailscaled keeps in its state and that this restates at boot and deploy.
Pass #:requirement REQ before the arguments to override '(tailscaled)."
  (match arguments
    ((#:requirement requirement . args)
     (shepherd-service
      (provision (list name))
      (requirement requirement)
      (one-shot? #t)
      (documentation documentation)
      (start #~(lambda _
                 (let loop ((tries 30))
                   (cond ((eqv? 0 (status:exit-val
                                   (spawn-command
                                    (list #$(file-append tailscale "/bin/tailscale") #$@args))))
                          #t)
                         ((> tries 1) (sleep 1) (loop (- tries 1)))
                         (else #f)))))))
    (args
     (apply tailscale-one-shot name documentation #:requirement '(tailscaled) args))))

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
