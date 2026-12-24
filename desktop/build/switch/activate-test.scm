(use-modules (engstrand system activate) (gnu packages base) (gnu services shepherd) (guix derivations)
             (guix gexp) (guix monads) (guix store) (ice-9 match))

;; Prints the program, then a store item that no service here names, for a process of an old build.
;; RESTART_CASE is "name=mode ...": the services of %restart-order in the target, and whether the
;; new definition runs or exits at once.

(define (target name auto-start?)
  (shepherd-service
   (provision (list name))
   (auto-start? auto-start?)
   (start #~(const #t))
   (stop #~(const #f))))

(define (daemon name mode)
  (shepherd-service
   (provision (list name))
   (auto-start? #f)
   (respawn? #f)
   (start (if (string=? mode "broken")
              #~(make-forkexec-constructor (list #$(file-append coreutils "/bin/false")))
              #~(make-forkexec-constructor (list #$(file-append coreutils "/bin/sleep") "1000"))))
   (stop #~(make-kill-destructor))))

(define daemons
  (map (lambda (entry)
         (match (string-split entry #\=)
           ((name mode) (daemon (string->symbol name) mode))))
       (string-tokenize (or (getenv "RESTART_CASE") ""))))

(with-store store
  (for-each
   (lambda (object)
     (let ((drv (run-with-store store (lower-object object))))
       (build-derivations store (list drv))
       (format #t "~a~%" (derivation->output-path drv))))
   (list (services-program (append ;; The system's own base services hold transient.
                                   (list (target 'a #t) (target 'd #t) (target 'e #f) (target 'transient #t)) daemons))
         coreutils
         coreutils-minimal)))
