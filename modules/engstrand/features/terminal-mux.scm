(define-module (engstrand features terminal-mux)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages jjui)
  #:use-module (engstrand packages jujutsu)
  #:use-module (engstrand packages kaj)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:export (feature-familiar-terminal-mux))

;; Stop kaj cleanly via its PID file before user-processes SIGTERMs child shells,
;; so kaj writes its atomic checkpoint (~/.local/state/kaj/checkpoint.edn) and
;; structured skal values before exiting (up to 5 s wait, no pkill substring match).
(define %kaj-save-service
  (simple-service 'familiar-kaj-save shepherd-root-service-type
    (list (shepherd-service
           (provision '(kaj-save))
           (requirement '(user-processes))
           (documentation "Stop kaj via PID file before user-processes kill so checkpoints flush.")
           (start #~(const #t))
           (stop #~(lambda _
                     (use-modules (ice-9 ftw) (ice-9 textual-ports))
                     (let ((pids '()))
                       (when (file-exists? "/run/user")
                         (for-each
                          (lambda (uid-dir)
                            (let ((pid-file (string-append "/run/user/" uid-dir "/kaj/kaj.pid")))
                              (when (file-exists? pid-file)
                                (let* ((txt (false-if-exception
                                             (call-with-input-file pid-file get-string-all)))
                                       (pid (and txt (string->number (string-trim-both txt)))))
                                  (when (and pid (> pid 1))
                                    (false-if-exception (kill pid SIGTERM))
                                    (set! pids (cons pid pids)))))))
                          (or (scandir "/run/user" (lambda (n) (not (member n '("." ".."))))) '())))
                       (let loop ((i 0))
                         (when (and (< i 50)
                                    (any (lambda (pid)
                                           (false-if-exception (begin (kill pid 0) #t)))
                                         pids))
                           (sleep 1/10)
                           (loop (+ i 1)))))
                     #f))))))

(define (feature-familiar-terminal-mux)
  (feature-package-set
   'familiar-terminal-mux
   #:home-packages (list kaj jjui jujutsu)
   #:system-services (list %kaj-save-service)))
