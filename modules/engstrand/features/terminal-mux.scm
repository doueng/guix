(define-module (engstrand features terminal-mux)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages brygga)
  #:use-module (engstrand packages jjui)
  #:use-module (engstrand packages jujutsu)
  #:use-module (engstrand packages rex)
  #:use-module ((gnu packages linux) #:select (procps))
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:export (feature-familiar-terminal-mux))

;; Stop Rex before user-processes SIGTERMs its children, or Rex drops panes as children exit.
(define %rex-server-pattern "/bin/rex server run")

(define %rex-save-service
  (simple-service 'familiar-rex-save shepherd-root-service-type
    (list (shepherd-service
           (provision '(rex-save))
           (requirement '(user-processes))
           (documentation "Stop Rex before the last kill, so it saves every pane.")
           (start #~(const #t))
           (stop #~(lambda _
                     (spawn-command (list #$(file-append procps "/bin/pkill") "-TERM" "-f" #$%rex-server-pattern))
                     (let loop ((i 0))
                       (when (and (< i 50)
                                  (eqv? 0 (status:exit-val
                                           (spawn-command (list #$(file-append procps "/bin/pgrep") "-f" #$%rex-server-pattern)))))
                         (sleep 1/10)
                         (loop (+ i 1))))
                     #f))))))

(define (feature-familiar-terminal-mux)
  (feature-package-set
   'familiar-terminal-mux
   #:home-packages (list rex brygga-panes jjui jujutsu)
   #:system-services (list %rex-save-service)))
