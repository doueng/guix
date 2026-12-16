(define-module (engstrand features agent-control)
  #:use-module (engstrand features packages)
  #:use-module (gnu packages window-management)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:use-module (engstrand system sudoers)
  #:use-module (srfi srfi-1)
  #:export (feature-familiar-agent-control))

;;; Root equivalents stay out: reconfigure builds whatever the writable repo describes, and
;;; offload may name only the root-owned /etc/guix/machines.scm.  sudoers reads "" as
;;; "no arguments" only when it is the whole argument list.

(define %herd "/run/current-system/profile/bin/herd")
(define %guix "/run/current-system/profile/bin/guix")
(define %bin "/run/current-system/profile/bin/")

;; NetworkManager and iwd stay out: restarting them restarts ssh-daemon.
(define %restartable-services
  '("bluetooth" "roder" "ntpd" "tailscaled" "upower-daemon"))

;; Stopping and starting roder (features/input.scm), as its live checks do,
;; and beatdropd (T492): stopping it is the speakers' emergency stop, since
;; the kernel mutes the amplifiers without its lease, and its log carries the
;; thermal limits and faults the bring-up checks read.
(define %swappable-services '("roder" "beatdropd"))

(define %agent-sudoers
  (simple-service 'familiar-agent-sudoers sudoers-service-type
    (list
     ;; Guix Home also installs herd; resolve system binaries first so bare
     ;; `sudo herd ...` matches the NOPASSWD rules below.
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
                                   ;; Shepherd disables a service that keeps failing.
                                   (string-append %herd " enable " service)
                                   ;; Root-only logs, read to see why one failed
                                   ;; (cat avoids losing beatdropd's start lines after
                                   ;; 50+ mute/unmute cycles scroll past 100 lines).
                                   (string-append %bin "tail -n 100 /var/log/" service ".log")
                                   (string-append %bin "cat /var/log/" service ".log")))
                           %swappable-services)
               ;; roder bench measures the running remapper's added latency
               ;; through a uinput keyboard of its own, not the real one.
               (list (string-append %bin "roder bench")
                     (string-append %bin "roder bench *")))
       ", ")))))

(define (feature-familiar-agent-control)
  (feature-package-set
   'familiar-agent-control
   ;; sway runs desktop/bin/test-display's headless compositor.
   #:home-packages (list sway)
   #:system-services (list %agent-sudoers)))
