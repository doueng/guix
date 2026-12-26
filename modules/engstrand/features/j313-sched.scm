(define-module (engstrand features j313-sched)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages j313-sched)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:export (feature-familiar-j313-sched))

(define %j313-schedd-service
  (simple-service 'familiar-j313-schedd shepherd-root-service-type
    (list (shepherd-service
           (provision '(j313-schedd))
           (requirement '(file-systems user-processes))
           (documentation "Load and supervise the J313 M1 sched_ext BPF scheduler.")
           (respawn? #t)
           (respawn-delay 10)
           (respawn-limit #~'(3 . 60))
           (start #~(make-forkexec-constructor
                     (list #$(file-append j313-sched "/bin/j313-schedd")
                           "--pin-dir" "/sys/fs/bpf/j313_sched"
                           "--user-uid" "1000")
                     #:log-file "/var/log/j313-schedd.log"))
           (stop #~(make-kill-destructor))))))

(define (feature-familiar-j313-sched)
  (feature-package-set
   'familiar-j313-sched
   #:system-packages (list j313-sched)
   #:system-services (list %j313-schedd-service)))
