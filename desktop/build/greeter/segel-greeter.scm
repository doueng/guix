;; segel-greeter: what greetd runs as its greeter (T370). It runs segel's
;; greeter and, when segel cannot show it, the fallback instead, so a broken
;; segel never locks the person out.
;;
;; usage: guile --no-auto-compile segel-greeter.scm LOG TIMEOUT SEGEL CONFIG -- FALLBACK [ARG...]
;;
;; SEGEL runs as `SEGEL --greeter CONFIG`, its stderr appended to LOG (which
;; starts over past 1 MiB). It prints `segel-greeter: ready` once its first
;; frame is drawn. Then:
;;   - no ready line within TIMEOUT seconds: segel is killed, FALLBACK runs;
;;   - segel exits before it is ready, or exits non-zero after: FALLBACK runs;
;;   - segel exits 0 after it was ready (the person logged in): exit 0, and
;;     greetd starts the session.
;; FALLBACK (tuigreet) replaces this process, on the VT greetd gave it.
(use-modules (ice-9 match) (ice-9 rdelim))

(define (since-boot)
  ;; Seconds since power-on, for the log: how long boot took to show the card.
  (catch #t
    (lambda () (call-with-input-file "/proc/uptime" read))
    (lambda _ "?")))

(define (fallback argv why)
  (format (current-error-port) "segel-greeter: ~a; ~a this time~%" why (car argv))
  (force-output (current-error-port))
  (apply execl (car argv) argv))

(define (open-log file)
  (when (and (file-exists? file) (> (stat:size (stat file)) (* 1024 1024)))
    (delete-file file))
  (let ((log (open-file file "a")))
    (setvbuf log 'line)
    log))

(define (status-text status)
  (cond ((status:exit-val status) => (lambda (v) (format #f "exit ~a" v)))
        ((status:term-sig status) => (lambda (s) (format #f "signal ~a" s)))
        (else (format #f "status ~a" status))))

(define (run log-file timeout segel config fallback-argv)
  (let ((log (open-log log-file)))
    (set-current-error-port log)
    (format log "segel-greeter: starting segel at ~a s since boot~%" (since-boot))
    (match (pipe)
      ((in . out)
       (let ((pid (catch #t
                    (lambda () (spawn segel (list segel "--greeter" config) #:output out #:error log))
                    (lambda (key . args)
                      (fallback fallback-argv (format #f "segel did not start (~a ~s)" key args))))))
         (close-port out)
         (let wait ((left timeout))
           (match (select (list in) '() '() 1)
             (((_) _ _)
              (let ((line (read-line in)))
                (cond
                 ((eof-object? line)
                  (match (waitpid pid)
                    ((_ . status)
                     (fallback fallback-argv
                               (string-append "segel ended before its first frame (" (status-text status) ")")))))
                 ((string=? line "segel-greeter: ready")
                  (format log "segel-greeter: segel ready at ~a s since boot~%" (since-boot))
                  (match (waitpid pid)
                    ((_ . status)
                     (if (eqv? 0 (status:exit-val status))
                         (exit 0)
                         (fallback fallback-argv
                                   (string-append "segel ended (" (status-text status) ")"))))))
                 (else (wait left)))))
             (_ (if (> left 1)
                    (wait (- left 1))
                    (begin
                      (false-if-exception (kill pid SIGKILL))
                      (waitpid pid)
                      (fallback fallback-argv
                                (format #f "segel showed nothing in ~a s" timeout))))))))))))

(match (cdr (command-line))
  ((log timeout segel config "--" fallback ...)
   (run log (string->number timeout) segel config fallback))
  (_ (format (current-error-port)
             "usage: segel-greeter.scm LOG TIMEOUT SEGEL CONFIG -- FALLBACK [ARG...]~%")
     (exit 2)))
