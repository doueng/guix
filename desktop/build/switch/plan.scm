(use-modules (engstrand system activate)
             (gnu system)
             (guix derivations)
             (guix gexp)
             (guix monads)
             (guix profiles)
             (guix store)
             (guix ui)
             ((guix scripts build) #:select (register-root*))
             (guix scripts system)
             (guix scripts system reconfigure)
             (ice-9 match))

(define %system-profile "/var/guix/profiles/system")

(define (plan file root)
  (let* ((os (operating-system-with-provenance (read-operating-system file) file))
         (generations (sort (generation-numbers %system-profile) <))
         (bootcfg (operating-system-bootcfg
                   os (map boot-parameters->menu-entry (profile-boot-parameters)))))
    (check-forward-update ensure-forward-reconfigure)
    (with-store store
      (run-with-store store
        (mlet* %store-monad ((sys (operating-system-derivation os))
                             (act (lower-object (activate-program os bootcfg generations)))
                             (_ (register-root* (map derivation-file-name (list sys act)) root)))
          (format #t "system ~a~%activate ~a~%"
                  (derivation-file-name sys) (derivation-file-name act))
          (return #t))))))

(with-error-handling
  (match (command-line)
    ((_ file root) (plan file root))
    (_ (leave (G_ "usage: plan.scm CONFIG ROOT~%")))))
