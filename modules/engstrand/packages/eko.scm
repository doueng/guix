(define-module (engstrand packages eko)
  #:use-module (engstrand packages assets))

;; eko (T446), push-to-talk dictation in Zig: NVIDIA's Parakeet model on the
;; M1's NEON cores (~/.local/share/eko), with no process between dictations. Built from its
;; checkout like Tern: its guix.scm defines the package (a static aarch64
;; musl binary with pw-record and wtype as store paths).
(define-public eko (checkout-package "eko" (checkout-dir "EKO_DIR" "eko")))
