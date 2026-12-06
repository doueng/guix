(define-module (engstrand features input)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages roder)
  #:use-module (gnu services)
  #:use-module (gnu services linux)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:export (feature-familiar-input))

;;; The keyboard's remaps and synthetic input (T259): roder grabs the
;;; internal keyboard, applies desktop/configs/keybindings/remap.edn and types
;;; for Workers and tests over /run/roder.sock.

;; roder reads the user's remap.edn in place (stowed from the repo), so an edit
;; applies with `roder reload`; /etc's copy from the last switch runs when that
;; file is missing or fails to compile.
(define %roder-service
  (simple-service 'familiar-roder shepherd-root-service-type
    (list (shepherd-service
            ;; keyway is roder's old name: it lets the running keyway
            ;; service be replaced by `herd restart keyway` after the switch,
            ;; and keeps that command working for one cycle.
            (provision '(roder keyway))
            (requirement '(udev kernel-module-loader))
            (documentation "roder: the keyboard's remaps, layers and synthetic input.")
            (start #~(let* ((user (getpwnam "engstrand"))
                            (start
                             (make-forkexec-constructor
                              (list #$(file-append roder "/bin/roder") "run"
                                    "-c" (string-append (passwd:dir user) "/.config/keybindings/remap.edn")
                                    "--fallback" "/etc/roder/remap.edn"
                                    "--socket" "/run/roder.sock"
                                    "--owner" (string-append (number->string (passwd:uid user)) ":"
                                                             (number->string (passwd:gid user))))
                              #:log-file "/var/log/roder.log")))
                       ;; /run/keyway.sock leads to roder's socket for one
                       ;; cycle, for clients built before the rename.
                       (lambda args
                         (false-if-exception (delete-file "/run/keyway.sock"))
                         (false-if-exception (symlink "/run/roder.sock" "/run/keyway.sock"))
                         (apply start args))))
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
