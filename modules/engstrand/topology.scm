(define-module (engstrand topology)
  ;; Single source of truth for machine identity, tailnet names, ports and
  ;; substitute URLs shared across laptop, builder and bootstrap configs.
  #:export (%user
            %home-dir
            %tailnet-domain
            %laptop-host
            %builder-host
            %builder-publish-url
            %builder-ssh-port
            %tailscale-port
            %upstream-substitute-urls))

(define %user "engstrand")
(define %home-dir (string-append "/home/" %user))
(define %tailnet-domain "tailbf68ad.ts.net")
(define %laptop-host "asahi-guix")
(define %builder-host (string-append "guix-builder." %tailnet-domain))
(define %builder-publish-url (string-append "http://" %builder-host ":8080"))
(define %builder-ssh-port 2222)
;; WireGuard's UDP port on both machines.  The builder's nftables.conf and the
;; laptop's firewall-ipv{4,6}.rules (system/) admit it by number.
(define %tailscale-port 41641)
(define %upstream-substitute-urls
  '("https://bordeaux.guix.gnu.org"
    "https://ci.guix.gnu.org"))
