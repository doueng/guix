(define-module (engstrand features agent-control)
  #:use-module (engstrand features packages)
  #:use-module (gnu packages window-management)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:use-module (engstrand system sudoers)
  #:use-module (srfi srfi-1)
  #:export (feature-familiar-agent-control))

(define %herd "/run/current-system/profile/bin/herd")
(define %guix "/run/current-system/profile/bin/guix")
(define %bin "/run/current-system/profile/bin/")

;; NetworkManager and iwd omitted: restarting them restarts ssh-daemon.
(define %restartable-services
  '("bluetooth" "roder" "ntpd" "tailscaled" "upower-daemon"))

(define %swappable-services '("roder" "beatdropd" "j313-schedd"))

(define %agent-sudoers
  (simple-service 'familiar-agent-sudoers sudoers-service-type
    (list
     ;; Resolve system profile before Guix Home so bare `sudo herd` matches NOPASSWD rules.
     "Defaults:engstrand secure_path=\"/run/current-system/profile/sbin:/run/current-system/profile/bin:/run/privileged/bin\""
     (string-append
      "engstrand ALL=(root) NOPASSWD: "
      (string-join
       (append (list (string-append %herd " status")
                     (string-append %herd " status *")
                     (string-append %guix " offload test /etc/guix/machines.scm")
                     (string-append %guix " offload status /etc/guix/machines.scm"))
               (map (lambda (service)
                      (string-append %herd " restart " service))
                    %restartable-services)
               (append-map (lambda (service)
                             (list (string-append %herd " start " service)
                                   (string-append %herd " stop " service)
                                   (string-append %herd " enable " service)
                                   (string-append %bin "tail -n 100 /var/log/" service ".log")
                                   (string-append %bin "cat /var/log/" service ".log")))
                           %swappable-services)
               (list (string-append %bin "roder bench")
                     (string-append %bin "roder bench *")
                     ;; Loads j313_sched through the kernel verifier and exits, never attaching.
                     (string-append %bin "j313-schedd --verify")))
       ", ")))))

(define (feature-familiar-agent-control)
  (feature-package-set
   'familiar-agent-control
   #:home-packages (list sway)
   #:system-services (list %agent-sudoers)))
