(define-module (engstrand packages skal)
  #:use-module (engstrand packages assets))

(define-public skal (checkout-package "skal" (checkout-dir "SKAL_DIR" "skal")))
