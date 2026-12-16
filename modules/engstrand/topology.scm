(define-module (engstrand topology)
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
(define %tailscale-port 41641)
(define %upstream-substitute-urls
  '("https://bordeaux.guix.gnu.org"
    "https://ci.guix.gnu.org"))
