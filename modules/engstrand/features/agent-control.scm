(define-module (engstrand features agent-control)
  #:use-module (engstrand features input)
  #:use-module (engstrand features packages)
  #:use-module (gnu home services)
  #:use-module (gnu packages window-management)
  #:use-module (gnu packages xdisorg)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:use-module (rde system services admin)
  #:use-module (srfi srfi-1)
  #:export (feature-familiar-agent-control))

;;; Root equivalents stay out: reconfigure builds whatever the writable repo describes, and
;;; offload may name only the root-owned /etc/guix/machines.scm.  sudoers reads "" as
;;; "no arguments" only when it is the whole argument list.

(define %ydotool-socket "/run/ydotoold.socket")

(define %ydotoold-service
  (simple-service 'familiar-ydotoold shepherd-root-service-type
    (list (shepherd-service
           (provision '(ydotoold))
           (requirement '(udev kernel-module-loader))
           (documentation "Inject input upstream of kanata for the user (keyway's fallback).")
           (auto-start? (eq? %remapper 'kanata))
           (start #~(let ((user (getpwnam "engstrand")))
                      (make-forkexec-constructor
                       (list #$(file-append ydotool "/bin/ydotoold")
                             (string-append "--socket-path=" #$%ydotool-socket)
                             (string-append "--socket-own="
                                            (number->string (passwd:uid user)) ":"
                                            (number->string (passwd:gid user))))
                       #:log-file "/var/log/ydotoold.log")))
           (stop #~(make-kill-destructor))))))

(define %herd "/run/current-system/profile/bin/herd")
(define %guix "/run/current-system/profile/bin/guix")
(define %bin "/run/current-system/profile/bin/")

;; NetworkManager and iwd stay out: restarting them restarts ssh-daemon.
(define %restartable-services
  '("bluetooth" "kanata" "keyway" "ntpd" "tailscaled" "upower-daemon" "ydotoold"))

;; Swapping keyway for its fallback and back (features/input.scm).
(define %swappable-services '("kanata" "keyway" "ydotoold"))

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
                                   ;; Root-only logs, read to see why one failed.
                                   (string-append %bin "tail -n 100 /var/log/" service ".log")))
                           %swappable-services)
               ;; keyway bench measures the running remapper's added latency
               ;; through a uinput keyboard of its own, not the real one.
               (list (string-append %bin "keyway bench")
                     (string-append %bin "keyway bench *")))
       ", ")))))

(define (feature-familiar-agent-control)
  (feature-package-set
   'familiar-agent-control
   ;; sway runs desktop/bin/test-display's headless compositor.
   #:home-packages (list ydotool sway)
   #:home-services
   (list (simple-service 'familiar-ydotool-socket
                         home-environment-variables-service-type
                         `(("YDOTOOL_SOCKET" . ,%ydotool-socket))))
   #:system-services (list %ydotoold-service %agent-sudoers)))
