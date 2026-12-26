(use-modules (guix derivations) (guix gexp) (guix monads) (guix scripts build) (guix store) (ice-9 match))

(match (command-line)
  ((_ tag root)
   (with-store store
     (run-with-store store
       (mlet* %store-monad ((sys (gexp->derivation "roots-test-system"
                                   #~(call-with-output-file #$output (lambda (port) (display #$tag port)))
                                   #:local-build? #t))
                            (act (gexp->script "activate-system.scm" #~(display #$tag)))
                            (_ (register-root* (map derivation-file-name (list sys act)) root)))
         (format #t "~a~%~a~%" (derivation-file-name sys) (derivation-file-name act))
         (return #t))))))
