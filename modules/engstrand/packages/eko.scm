(define-module (engstrand packages eko)
  #:use-module (engstrand packages assets))

(define-public eko (checkout-package "eko" (checkout-dir "EKO_DIR" "eko")))
