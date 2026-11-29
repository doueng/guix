(define-module (engstrand features input)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages keyway)
  #:use-module (gnu packages rust-apps)
  #:use-module (gnu services)
  #:use-module (gnu services linux)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:export (%remapper feature-familiar-input))

;;; The keyboard's remaps and synthetic input (T259).  keyway grabs the
;;; internal keyboard, applies desktop/configs/keybindings/remap.edn and types
;;; for Workers and tests over /run/keyway.sock.  kanata (remaps) and ydotoold
;;; (synthetic input, in agent-control.scm) are the fallback: installed, not
;;; started.  To fall back at once, without a reconfigure:
;;;   sudo herd stop keyway && sudo herd start kanata && sudo herd start ydotoold
;;; To make the fallback stick, set %remapper to 'kanata and make switch.

(define %remapper 'keyway)

(define %kanata-address "127.0.0.1:7333")

(define %kanata-service
  (simple-service 'familiar-kanata shepherd-root-service-type
    (list (shepherd-service
            (provision '(kanata))
            (requirement '(udev kernel-module-loader))
            (documentation "Personal keyboard layers (the fallback for keyway).")
            (auto-start? (eq? %remapper 'kanata))
            (start #~(make-forkexec-constructor
                       (list #$(file-append kanata "/bin/kanata")
                             "--cfg" "/etc/kanata/kanata.kbd"
                             "--port" #$%kanata-address)
                       #:log-file "/var/log/kanata.log"))
            (stop #~(make-kill-destructor))))))

;; keyway reads the user's remap.edn in place (stowed from the repo), so an edit
;; applies with `keyway reload`; /etc's copy from the last switch runs when that
;; file is missing or fails to compile.
(define %keyway-service
  (simple-service 'familiar-keyway shepherd-root-service-type
    (list (shepherd-service
            (provision '(keyway))
            (requirement '(udev kernel-module-loader))
            (documentation "keyway: the keyboard's remaps, layers and synthetic input.")
            (auto-start? (eq? %remapper 'keyway))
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
   #:system-packages (list keyway kanata)
   #:system-services
   (list %keyway-service
         %kanata-service
         (simple-service 'familiar-uinput kernel-module-loader-service-type
                         '("uinput"))
         (simple-service 'familiar-input-config etc-service-type
                         `(("keyway/remap.edn"
                            ,(package-asset "desktop/configs/keybindings/remap.edn"))
                           ("kanata/kanata.kbd"
                            ,(package-asset "desktop/kanata.kbd")))))))
