(define-module (engstrand features terminal-mux)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages ghostty)
  #:use-module (engstrand packages jjui)
  #:use-module (engstrand packages jujutsu)
  #:use-module (engstrand packages rex)
  #:use-module ((gnu packages linux) #:select (procps))
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:export (feature-familiar-terminal-mux))

;; The terminal multiplexer: Ghostty drawing a Rex session through the bb
;; brygga client (T207, T236). The client starts the local Rex server
;; itself, with the window's environment. brygga-render is its C half, built on
;; libghostty-vt; brygga-panes draws the windows mode's pane windows itself when
;; BRYGGA_PANES_MODE=own (T232 step 4); jjui and jj run in its startup tabs.

;; A reboot or power-off ends with one SIGTERM to every process (the stop of
;; user-processes). Rex closes a pane whose program exits, so a program that
;; died before Rex's final save took its pane along, and the boot after came
;; back with fewer tabs (T234). Stopping Rex first, while its programs still
;; run, saves every pane: rex-save is stopped before user-processes, and its
;; stop sends each Rex server SIGTERM and waits up to 5 s for it to save and
;; exit. The client also keeps its own panes open when their programs exit.
(define %rex-server-pattern "/bin/rex server run")

(define %rex-save-service
  (simple-service 'familiar-rex-save shepherd-root-service-type
    (list (shepherd-service
           (provision '(rex-save))
           (requirement '(user-processes))
           (documentation "Stop Rex before the last kill, so it saves every pane.")
           (start #~(const #t))
           (stop #~(lambda _
                     (system* #$(file-append procps "/bin/pkill") "-TERM" "-f" #$%rex-server-pattern)
                     (let loop ((i 0))
                       (when (and (< i 50)
                                  (zero? (system* #$(file-append procps "/bin/pgrep") "-f" #$%rex-server-pattern)))
                         (usleep 100000)
                         (loop (+ i 1))))
                     #f))))))

(define (feature-familiar-terminal-mux)
  (feature-package-set
   'familiar-terminal-mux
   #:home-packages (list rex brygga-render brygga-panes jjui jujutsu)
   #:system-services (list %rex-save-service)))
