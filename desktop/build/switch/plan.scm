;; make switch's one evaluation of the system (T465).
;;
;;   guix repl -L MODULES -- desktop/build/switch/plan.scm CONFIG
;;
;; guix system reconfigure evaluates CONFIG again after guix system build has
;; (about 21 s each). This evaluates it once and prints two derivations:
;;
;;   system DRV     what guix system build --save-provenance makes
;;   activate DRV   a program that does what reconfigure does after its build:
;;                  a new generation and the activation script, the boot menu
;;                  and the bootloader installer, then the Shepherd upgrade
;;
;; switch.bb builds both and runs the activate program with sudo. The
;; program refuses when the system generations changed since this plan, since
;; its boot menu lists them. modules/engstrand/system/activate.scm makes it of
;; Guix's own pieces (switch-system-program, install-bootloader-program,
;; operating-system-bootcfg); only the Shepherd part, which needs the live
;; services, runs its comparison at activation time.

(use-modules (engstrand system activate)
             (gnu system)
             (guix derivations)
             (guix gexp)
             (guix monads)
             (guix profiles)
             (guix store)
             (guix ui)
             (guix scripts system)
             (guix scripts system reconfigure)
             (ice-9 match))

(define %system-profile "/var/guix/profiles/system")

(define (plan file)
  (let* ((os (operating-system-with-provenance (read-operating-system file) file))
         (generations (sort (generation-numbers %system-profile) <))
         (bootcfg (operating-system-bootcfg
                   os (map boot-parameters->menu-entry (profile-boot-parameters)))))
    (check-forward-update ensure-forward-reconfigure)
    (with-store store
      (run-with-store store
        (mlet* %store-monad ((sys (operating-system-derivation os))
                             (act (lower-object (activate-program os bootcfg generations))))
          (format #t "system ~a~%activate ~a~%"
                  (derivation-file-name sys) (derivation-file-name act))
          (return #t))))))

(with-error-handling
  (match (command-line)
    ((_ file) (plan file))
    (_ (leave (G_ "usage: plan.scm CONFIG~%")))))
