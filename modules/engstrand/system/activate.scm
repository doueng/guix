(define-module (engstrand system activate)
  #:use-module (gnu bootloader)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (gnu system)
  #:use-module (guix gexp)
  #:use-module (guix scripts system reconfigure)
  #:use-module (srfi srfi-1)
  #:export (services-program
            activate-program))

;; Restarted when a switch leaves them on an old build, in this order: biogate makes a new
;; key pair, which cap-execd and bio-ssh-agent need, and may wait for segel, so what does not
;; need it comes first. desktop/lib/stale/collect.clj reads this list too. A restart of
;; these loses no session, connection or build; docs/reloading.html says what the others lose.
(define %restart-order
  '(j313-schedd root-helper biogate cap-execd bio-ssh-agent))

;; Until its owner made the key (`bio-ssh-agent init`), a start only trips the respawn limit.
(define %needs-key
  '((bio-ssh-agent . "/var/lib/bio-ssh-agent/key")))

(define %restart-modules
  '((engstrand build switch-restarts) (gnu services herd)))

(define (restart-targets services)
  (filter-map (lambda (name)
                (let ((service (find (lambda (s) (eq? name (shepherd-service-canonical-name s)))
                                     services)))
                  (and service
                       #~(#$name #$(shepherd-service-file service) #$(assq-ref %needs-key name)))))
              %restart-order))

(define (restart-program services)
  (program-file
   "restart-old-services.scm"
   (with-imported-modules %restart-modules
     #~(begin
         (use-modules (engstrand build switch-restarts) (gnu services herd) (ice-9 match))
         (match (cdr (command-line))
           ((socket state-file root activation)
            (parameterize ((%shepherd-socket-file socket) (%root root))
              (restart-all '#$(restart-targets services) state-file activation))))))))

(define (services-program services)
  "Return a program that upgrades PID 1 Shepherd to SERVICES (a list of
<shepherd-service>), then has it restart those of %restart-order that run an old build."
  (program-file
   "upgrade-shepherd-services.scm"
   (with-imported-modules %restart-modules
     #~(begin
         (use-modules (engstrand build switch-restarts) (gnu services herd) (srfi srfi-1) (ice-9 match))
         (define target '#$(map shepherd-service-provision services))
         (define auto-start
           '#$(map shepherd-service-canonical-name
                   (filter shepherd-service-auto-start? services)))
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
           (for-each (lambda (name)
                       (match (attempt (start-service name))
                         ((? string? why) (format (current-error-port) "shepherd: ~a did not start: ~a~%" name why))
                         (_ #t)))
                     (lset-difference eq? auto-start running)))
         (unless (null? to-unload)
           (format #t "shepherd: unloaded ~a~%" to-unload))
         (define state-file (or (getenv "SWITCH_RESTARTS_FILE") "/run/switch-restarts.edn"))
         (define root (or (getenv "SWITCH_RESTARTS_ROOT") ""))
         (parameterize ((%shepherd-socket-file socket)
                        (%root root)
                        (shepherd-message-port (%make-void-port "w")))
           ;; One from an earlier switch may still wait for segel, with that switch's services.
           (attempt (stop-service 'switch-restarts))
           (let ((names (map first (due '#$(restart-targets services)))))
             (write-state state-file (if (null? names) 'done 'running)
                          (map (lambda (name) (cons name #f)) names))
             (unless (null? names)
               (format #t "shepherd: restarting ~a, which run an old build~%" names)
               ;; Shepherd runs it, not this program: stopping cap-execd kills its process
               ;; group, and under make switch this program is in it.
               (match (attempt
                       (with-shepherd-action 'transient
                           ('spawn #$(restart-program services) socket state-file root
                                   (number->string (getppid)) #:name 'switch-restarts)
                           result result))
                 ((? string? why)
                  (write-state state-file 'done (map (lambda (name) (cons name why)) names))
                  (format (current-error-port) "shepherd: restarting them failed: ~a~%" why))
                 (_ #t)))))))))

(define (activate-program os bootcfg generations)
  "Return a root program that verifies system generations match GENERATIONS,
switches to OS, installs BOOTCFG, and upgrades Shepherd services."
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