(define-module (engstrand system activate)
  ;; What guix system reconfigure does after its build, as programs make
  ;; switch builds beside the system and runs with sudo (T465,
  ;; desktop/build/switch/plan.scm), so the config is evaluated once.
  #:use-module (gnu bootloader)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (gnu system)
  #:use-module (guix gexp)
  #:use-module (guix scripts system reconfigure)
  #:use-module (srfi srfi-1)
  #:export (services-program
            activate-program))

(define (services-program services)
  "A program that upgrades PID 1 to SERVICES, a list of <shepherd-service>,
as upgrade-shepherd-services does: load their files, unload the live services
that are gone (with all their dependents, never root, shepherd or a transient
one) and start the auto-start ones that are not running."
  (program-file
   "upgrade-shepherd-services.scm"
   (with-imported-modules '((gnu services herd))
     #~(begin
         (use-modules (gnu services herd) (srfi srfi-1) (ice-9 match))
         (define target '#$(map shepherd-service-provision services))
         (define auto-start
           '#$(map shepherd-service-canonical-name
                   (filter shepherd-service-auto-start? services)))
         ;; SHEPHERD_SOCKET points it at a test's own shepherd (activate-test.bb).
         (define socket (or (getenv "SHEPHERD_SOCKET") (%shepherd-socket-file)))
         (define live (parameterize ((%shepherd-socket-file socket)) (or (current-services) '())))
         (define (canonical s) (first (live-service-provision s)))
         (define (in-target? name) (any (lambda (p) (memq name p)) target))
         (define (dependents s)
           (filter (lambda (d)
                     (any (lambda (r) (memq r (live-service-provision s)))
                          (live-service-requirement d)))
                   live))
         (define (obsolete? s)
           (and (not (in-target? (canonical s)))
                (every obsolete? (dependents s))))
         (define to-unload
           (map canonical
                (remove (lambda (s)
                          (or (memq (canonical s) '(root shepherd))
                              (live-service-transient? s)))
                        (filter obsolete? live))))
         (define running (map canonical (filter live-service-running live)))
         (parameterize ((%shepherd-socket-file socket))
           (parameterize ((shepherd-message-port (%make-void-port "w")))
             (load-services '#$(map shepherd-service-file services)))
           (for-each unload-service to-unload)
           (for-each start-service (lset-difference eq? auto-start running)))
         (unless (null? to-unload)
           (format #t "shepherd: unloaded ~a~%" to-unload))))))

(define (activate-program os bootcfg generations)
  "The program switch.bb runs as root: refuse unless the system generations
are still GENERATIONS, whose entries BOOTCFG lists, then switch to OS, install
the bootloader and upgrade the Shepherd services, in reconfigure's order."
  (let* ((config (operating-system-bootloader os))
         (bootloader (bootloader-configuration-bootloader config)))
    (program-file
     "activate-system.scm"
     (with-imported-modules '((guix build utils))
       #~(begin
           (use-modules (guix build utils) (ice-9 ftw) (ice-9 match) (srfi srfi-1))
           (define (generations)
             (sort (filter-map (lambda (f)
                                 (match (string-split f #\-)
                                   (("system" n "link") (string->number n))
                                   (_ #f)))
                               (scandir "/var/guix/profiles"))
                   <))
           (unless (equal? (generations) '#$generations)
             (format (current-error-port)
                     "activate: the system generations changed since make switch planned this one (~a, now ~a); run make switch again~%"
                     '#$generations (generations))
             (exit 2))
           (format #t "activating system...~%")
           (invoke #$(switch-system-program os))
           (invoke #$(install-bootloader-program
                      (bootloader-installer bootloader)
                      (bootloader-disk-image-installer bootloader)
                      #~#+(bootloader-package bootloader)
                      bootcfg
                      (bootloader-configuration-file bootloader)
                      (bootloader-configuration-targets config)
                      "/"))
           (format #t "bootloader successfully installed on '~a'~%"
                   '#$(bootloader-configuration-targets config))
           (unless (zero? (system* #$(services-program
                                      (shepherd-configuration-services
                                       (service-value
                                        (fold-services (operating-system-services os)
                                                       #:target-type shepherd-root-service-type))))))
             (format (current-error-port)
                     "activate: warning: upgrading the Shepherd services failed; herd status shows them~%")))))))