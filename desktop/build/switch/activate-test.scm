(use-modules (engstrand system activate) (gnu services shepherd) (guix derivations) (guix gexp) (guix monads) (guix store))

(define (target name auto-start?)
  (shepherd-service
   (provision (list name))
   (auto-start? auto-start?)
   (start #~(const #t))
   (stop #~(const #f))))

(with-store store
  (let ((drv (run-with-store store
               (mlet %store-monad ((drv (lower-object (services-program
                                                       (list (target 'a #t) (target 'd #t) (target 'e #f))))))
                 (mbegin %store-monad
                   (built-derivations (list drv))
                   (return drv))))))
    (format #t "~a~%" (derivation->output-path drv))))
