(define-module (engstrand packages ane-d)
  #:use-module (engstrand packages assets))

(define-public ane-d (checkout-package "ane-d" (checkout-dir "ANE_D_DIR" "ane-d")))
