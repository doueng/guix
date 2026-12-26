;; Headless Guix System VM for QEMU TCG -icount time-warping tests:
;; exercises real elogind linger + Home Shepherd survival across logins,
;; Shepherd respawn backoff/limit throttling, and 1-minute + 4-hour cron
;; timers (Shepherd + mcron) in seconds of wall-clock time.
(use-modules (gnu) (guix gexp) (gnu bootloader u-boot)
             (gnu services base) (gnu services dbus) (gnu services desktop)
             (gnu services mcron) (gnu services shepherd)
             (gnu packages admin) (gnu packages bash) (gnu packages base)
             (gnu packages glib) (gnu packages linux)
             (engstrand packages snabb))

(define %linger-activation
  (simple-service 'sysvm-elogind-linger activation-service-type
    #~(let ((dir "/var/lib/elogind/linger"))
        (for-each (lambda (d) (unless (file-exists? d) (mkdir d #o755)))
                  (list "/var/lib/elogind" dir))
        (close-port (open-file (string-append dir "/alice") "a")))))

(define %mcron-4h-job
  #~(job "0 */4 * * *"
         #$(program-file "sysvm-mcron-4h"
             #~(let ((port (open-file "/tmp/mcron-4h.log" "a")))
                 (format port "~a\n" (current-time))
                 (close-port port)))
         #:user "root"))

(define %home-shepherd-config
  (scheme-file
   "home-shepherd.scm"
   #~(begin
       (use-modules (shepherd service)
                    (shepherd service timer))

       (define runtime-dir (or (getenv "XDG_RUNTIME_DIR") "/tmp"))
       (define dbus-addr (string-append "unix:path=" runtime-dir "/bus"))

       (define (append-epoch path)
         (let ((port (open-file path "a")))
           (format port "~a\n" (current-time))
           (close-port port)))

       (define session-dbus
         (service '(session-dbus)
                  #:documentation "Session D-Bus for linger survival check."
                  #:respawn? #t
                  #:start (make-forkexec-constructor
                           (list #$(file-append dbus "/bin/dbus-daemon")
                                 "--session" "--nofork"
                                 (string-append "--address=" dbus-addr)))
                  #:stop (make-kill-destructor)))

       (define timer-1m
         (service '(timer-1m)
                  #:documentation "1-minute Shepherd timer (obs-collector cadence)."
                  #:start (make-timer-constructor
                           (cron-string->calendar-event "* * * * *")
                           (lambda () (append-epoch "/tmp/shepherd-1m.log")))
                  #:stop (make-timer-destructor)
                  #:actions (list timer-trigger-action)))

       (define timer-4h
         (service '(timer-4h)
                  #:documentation "4-hour Shepherd timer (second-brain-push-x cadence)."
                  #:start (make-timer-constructor
                           (cron-string->calendar-event "0 */4 * * *")
                           (command (list #$(file-append bash-minimal "/bin/sh")
                                          "-c"
                                          (string-append #$(file-append coreutils "/bin/date")
                                                         " +%s >> /tmp/shepherd-4h.log")))
                           #:max-duration 60
                           #:wait-for-termination? #t)
                  #:stop (make-timer-destructor)
                  #:actions (list timer-trigger-action)))

       (define flaky-backoff
         (service '(flaky-backoff)
                  #:documentation "Always-failing service to exercise respawn-delay & respawn-limit."
                  #:respawn? #t
                  #:respawn-delay 30
                  #:respawn-limit '(3 . 180)
                  #:start (make-forkexec-constructor
                           (list #$(file-append bash-minimal "/bin/sh")
                                 "-c"
                                 (string-append #$(file-append coreutils "/bin/date")
                                                " +%s >> /tmp/respawn.log; exit 1")))
                  #:stop (make-kill-destructor)))

       (register-services (list session-dbus timer-1m timer-4h flaky-backoff))
       (start-in-the-background '(session-dbus timer-1m timer-4h)))))

(define %sysvm-etc
  (simple-service 'sysvm-etc etc-service-type
    `(("sysvm/home-shepherd.scm" ,%home-shepherd-config))))

(define %driver-script
  (program-file "run-sysvm-driver"
    #~(begin
        (let ((console (open-file "/dev/ttyAMA0" "w0")))
          (dup2 (fileno console) 1)
          (dup2 (fileno console) 2))
        (setenv "PATH" "/run/privileged/bin:/run/current-system/profile/bin:/run/current-system/profile/sbin")
        (execl #$(file-append snabb-bb "/bin/snabb") "snabb"
               "/repo/desktop/build/system-vm/vm-driver.bb"))))

(operating-system
  (host-name "sysvm")
  (timezone "UTC")
  (locale "en_US.utf8")
  (bootloader (bootloader-configuration
               (bootloader u-boot-bootloader)
               (targets '("/dev/vda"))))
  (kernel-arguments '("console=ttyAMA0"))
  (file-systems (cons (file-system (device "/dev/vda1") (mount-point "/") (type "ext4"))
                      %base-file-systems))
  (users (cons* (user-account
                 (name "root")
                 (group "root")
                 (uid 0)
                 (home-directory "/root")
                 (shell %driver-script))
                (user-account
                 (name "alice")
                 (group "users")
                 (home-directory "/home/alice")
                 (password (crypt "test" "$6$abc")))
                %base-user-accounts))
  (packages (cons* snabb-bb shepherd-1.0 dbus util-linux procps coreutils bash-minimal %base-packages))
  (services
   (cons* %linger-activation
          %sysvm-etc
          (service elogind-service-type)
          (service dbus-root-service-type)
          (service polkit-service-type)
          (service mcron-service-type
                   (mcron-configuration (jobs (list %mcron-4h-job))))
          (modify-services %base-services
            (mingetty-service-type config =>
              (if (string=? (mingetty-configuration-tty config) "tty1")
                  (mingetty-configuration (inherit config) (auto-login "root"))
                  config))))))
