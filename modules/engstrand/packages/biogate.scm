(define-module (engstrand packages biogate)
  #:use-module (engstrand packages zig)
  #:use-module (engstrand packages zig-helpers)
  #:use-module (guix build-system zig)
  #:use-module (guix packages)
  #:use-module ((guix licenses) #:prefix license:))

(define-public biogate
  (package
    (name "biogate")
    (version "0.1.0")
    (source (repo-zig-source "desktop/build/biogate" "biogate-checkout"))
    (build-system zig-build-system)
    (arguments
     (list
      #:zig zig-0.17
      #:zig-build-target "aarch64-linux-musl"
      #:zig-release-type "safe"
      #:install-source? #f
      #:phases (zig-warm-cache-phases)))
    (supported-systems '("aarch64-linux"))
    (home-page "https://github.com/doueng/guix")
    (synopsis "Touch ID and WebAuthn capability gate (biogate, cap-execd, bio-ssh-agent)")
    (description
     "biogate mints single-use 192-byte Ed25519 CapTokenV1 capabilities bound via
SO_PEERPIDFD to peer process identity and hashed arguments, backed by a Malm
Z3+Quint-verified state machine, direct /dev/sep-bio ioctl ABI v5, and a
root-owned Tailscale WebAuthn approval UI.  Installs biogate, cap-execd, and
bio-ssh-agent.")
    (license license:gpl3+)))
