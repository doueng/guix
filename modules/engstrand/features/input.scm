(define-module (engstrand features input)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages keyway)
  #:use-module (gnu services)
  #:use-module (gnu services linux)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:export (feature-familiar-input))

;;; The keyboard's remaps and synthetic input (T259): keyway grabs the
;;; internal keyboard, applies desktop/configs/keybindings/remap.edn and types
;;; for Workers and tests over /run/keyway.sock.

;; keyway reads the user's remap.edn in place (stowed from the repo), so an edit
;; applies with `keyway reload`; /etc's copy from the last switch runs when that
;; file is missing or fails to compile.
(define %keyway-service
  (simple-service 'familiar-keyway shepherd-root-service-type
    (list (shepherd-service
            (provision '(keyway))
            (requirement '(udev kernel-module-loader))
            (documentation "keyway: the keyboard's remaps, layers and synthetic input.")
            (start #~(let ((user (getpwnam "engstrand")))
                       (make-forkexec-constructor
                        (list #$(file-append keyway "/bin/keyway") "run"
                              "-c" (string-append (passwd:dir user) "/.config/keybindings/remap.edn")
                              "--fallback" "/etc/keyway/remap.edn"
                              "--socket" "/run/keyway.sock"
                              "--owner" (string-append (number->string (passwd:uid user)) ":"
                                                       (number->string (passwd:gid user))))
                        #:log-file "/var/log/keyway.log")))
            (stop #~(make-kill-destructor))))))

(define (feature-familiar-input)
  (feature-package-set
   'familiar-input
   #:system-packages (list keyway)
   #:system-services
   (list %keyway-service
         (simple-service 'familiar-uinput kernel-module-loader-service-type
                         '("uinput"))
         (simple-service 'familiar-input-config etc-service-type
                         `(("keyway/remap.edn"
                            ,(package-asset "desktop/configs/keybindings/remap.edn")))))))
