(define-module (engstrand features remote-access)
  #:use-module (engstrand features packages)
  #:use-module (gnu services)
  #:use-module (gnu services ssh)
  #:export (feature-familiar-remote-access))

;; sshd listens on every address, but the laptop's firewall (system/firewall.scm)
;; admits port 22 only on tailscale0, so it answers only over the tailnet.
(define (feature-familiar-remote-access)
  (feature-package-set
   'familiar-remote-access
   #:system-services
   (list (service openssh-service-type
                  (openssh-configuration
                   (permit-root-login #f)
                   (password-authentication? #f)
                   (allow-empty-passwords? #f)
                   ;; Also offer the hybrid ML-DSA-44+Ed25519 host key that ssh-keygen -A
                   ;; makes; clients that pinned Ed25519 keep using it (T296).
                   (extra-content "AllowUsers engstrand\nHostKeyAlgorithms +ssh-mldsa44-ed25519@openssh.com\n"))))))
