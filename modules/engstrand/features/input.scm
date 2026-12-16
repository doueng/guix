(define-module (engstrand features input)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages roder)
  #:use-module (gnu services)
  #:use-module (gnu services linux)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:export (feature-familiar-input))

(define %roder-service
  (simple-service 'familiar-roder shepherd-root-service-type
    (list (shepherd-service
            (provision '(roder))
            (requirement '(udev kernel-module-loader))
            (documentation "roder: the keyboard's remaps, layers and synthetic input.")
            (start #~(let ((user (getpwnam "engstrand")))
                       (make-forkexec-constructor
                         (list #$(file-append roder "/bin/roder") "run"
                               "-c" (string-append (passwd:dir user) "/.config/keybindings/remap.edn")
                               "--fallback" "/etc/roder/remap.edn"
                               "--socket" "/run/roder.sock"
                               "--owner" (string-append (number->string (passwd:uid user)) ":"
                                                        (number->string (passwd:gid user))))
                         #:log-file "/var/log/roder.log")))
            (stop #~(make-kill-destructor))))))

(define (feature-familiar-input)
  (feature-package-set
   'familiar-input
   #:system-packages (list roder)
   #:system-services
   (list %roder-service
         (simple-service 'familiar-uinput kernel-module-loader-service-type
                         '("uinput"))
         (simple-service 'familiar-input-config etc-service-type
                         `(("roder/remap.edn"
                            ,(package-asset "desktop/configs/keybindings/remap.edn")))))))
