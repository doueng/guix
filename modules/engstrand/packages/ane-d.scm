(define-module (engstrand packages ane-d)
  #:use-module (engstrand packages assets))

;; ane-d (T459), the M1 Neural Engine daemon in Zig: eko's encoder linears
;; run on /dev/accel/accel0 through it, and eko uses the CPU when it is not
;; there. Built from its checkout like eko: its guix.scm defines the package
;; (a static aarch64 musl binary).
(define-public ane-d (checkout-package "ane-d" (checkout-dir "ANE_D_DIR" "ane-d")))
