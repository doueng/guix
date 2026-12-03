(define-module (engstrand packages vela)
  #:use-module (engstrand packages assets))

;; vela, the Zig Wayland compositor with fastbb embedded. Built from its
;; checkout like Tern: its guix.scm defines the package and takes fastbb from
;; the checkout's deps/fastbb link, else FASTBB_DIR, else ../fastbb.
(define-public vela (checkout-package "vela" (checkout-dir "VELA_DIR" "vela")))
