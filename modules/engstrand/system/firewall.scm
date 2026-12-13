(define-module (engstrand system firewall)
  #:use-module (engstrand packages assets)
  #:use-module (gnu packages linux)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:export (%firewall-service))

;; The laptop's inbound firewall (T457): default deny on Wi-Fi and Ethernet,
;; everything on tailscale0, so sshd and anything else listening on 0.0.0.0
;; answer only over the tailnet.  The rules are firewall-ipv{4,6}.rules beside
;; this file.  Asahi's kernel lacks nf_tables' ip, ip6 and inet families, so
;; this is legacy iptables, which tailscaled also uses.  It loads the rules
;; with --noflush into the chain familiar-input and jumps to it from INPUT, so
;; tailscaled's own ts-input chain survives a restart of either service.
;; `herd stop familiar-firewall' unloads it; `herd restart' reloads it.
;; desktop/build/firewall/firewall.bb repeats these steps in its test.

(define %chain "familiar-input")

(define (firewall-steps)
  (list (list (file-append iptables "/sbin/iptables")
              (file-append iptables "/sbin/iptables-restore")
              (package-asset "modules/engstrand/system/firewall-ipv4.rules"))
        (list (file-append iptables "/sbin/ip6tables")
              (file-append iptables "/sbin/ip6tables-restore")
              (package-asset "modules/engstrand/system/firewall-ipv6.rules"))))

(define %firewall-service
  (simple-service 'familiar-firewall shepherd-root-service-type
    (list (shepherd-service
           (provision '(familiar-firewall))
           (requirement '())
           (documentation "Drop inbound traffic except replies, ICMP, DHCP, mDNS, Tailscale's port and tailscale0.")
           (start #~(lambda _
                      (define (load! table restore rules)
                        (and (zero? (system* restore "-w" "--noflush" rules))
                             (or (zero? (system* table "-w" "-C" "INPUT" "-j" #$%chain))
                                 (zero? (system* table "-w" "-A" "INPUT" "-j" #$%chain)))))
                      (and #$@(map (lambda (step) #~(apply load! (list #$@step)))
                                   (firewall-steps)))))
           (stop #~(lambda _
                     (define (unload! table)
                       (let loop ()
                         (when (zero? (system* table "-w" "-D" "INPUT" "-j" #$%chain))
                           (loop)))
                       (system* table "-w" "-F" #$%chain)
                       (system* table "-w" "-X" #$%chain))
                     #$@(map (lambda (step) #~(unload! #$(car step)))
                             (firewall-steps))
                     #f))))))
