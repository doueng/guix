(use-modules (ice-9 ftw)
             (srfi srfi-1))

(define args (cdr (command-line)))
(when (null? args)
  (display "usage: segel-session.scm SEGEL [ARG...]\n" (current-error-port))
  (exit 2))

(define segel (car args))
(define state
  (string-append (or (getenv "XDG_STATE_HOME")
                     (string-append (or (getenv "HOME") "/tmp") "/.local/state"))
                 "/segel"))

(define (mkdir-p dir)
  (unless (or (string-null? dir) (file-exists? dir))
    (mkdir-p (dirname dir))
    (false-if-exception (mkdir dir))))
(mkdir-p state)

(define log-file (string-append state "/session.log"))

(define (stamp)
  (strftime "%Y-%m-%d %H:%M:%S" (localtime (current-time))))

(define (note . parts)
  (let ((port (open-file log-file "a")))
    (display (string-append "segel-session " (stamp) ": " (apply string-append parts) "\n") port)
    (close-port port)))

(define signal-names
  '((1 . "SIGHUP") (2 . "SIGINT") (3 . "SIGQUIT") (4 . "SIGILL") (5 . "SIGTRAP")
    (6 . "SIGABRT") (7 . "SIGBUS") (8 . "SIGFPE") (9 . "SIGKILL") (11 . "SIGSEGV")
    (13 . "SIGPIPE") (15 . "SIGTERM")))

(define (signal-name n)
  (or (assv-ref signal-names n) (string-append "signal " (number->string n))))

(define (prune-cores!)
  (let* ((cores (filter (lambda (f) (string-prefix? "core-" f))
                        (or (scandir state) '())))
         (old (drop (sort cores string>?) (min 3 (length cores)))))
    (for-each (lambda (f) (false-if-exception (delete-file (string-append state "/" f)))) old)))

;; session-test.bb stands in for the kernel's core handler, which drops cores
;; when the disk is low.
(define core-dir (or (getenv "SEGEL_SESSION_CORE_DIR") "/var/lib/cores"))

(define (system-core pid started)
  (let* ((tag (string-append "." (number->string pid) "."))
         (f (find (lambda (f) (and (string-prefix? "core." f) (string-contains f tag)))
                  (or (scandir core-dir) '()))))
    (and f (>= (stat:mtime (stat (string-append core-dir "/" f))) started)
         (string-append core-dir "/" f))))

(define (keep-core! cwd started pid)
  (let ((core (find (lambda (f) (and (file-exists? f) (>= (stat:mtime (stat f)) started)))
                    (list (string-append cwd "/core")
                          (string-append cwd "/core." (number->string pid))))))
    (cond
     (core
      (let ((dest (string-append state "/core-"
                                 (strftime "%Y%m%d-%H%M%S" (localtime started))
                                 "-" (number->string pid))))
        (catch #t
          (lambda () (rename-file core dest))
          (lambda _ (copy-file core dest) (delete-file core)))
        (prune-cores!)
        (note "core saved: " dest " (binary " segel ")")))
     ((system-core pid started)
      => (lambda (f) (note "core saved: " f " (binary " segel ")"))))))

(define restart-status 75)
(define crash-window 60)
(define crashes-max 3)
(define restarts?
  (not (equal? (getenv "SEGEL_SESSION_RESTARTS") "0")))

(define (newest-segel)
  (let ((system "/run/current-system/profile/bin/segel"))
    (cond ((getenv "SEGEL_RESTART_BIN") => identity)
          ((file-exists? system) system)
          (else segel))))

(call-with-values (lambda () (getrlimit 'core))
  (lambda (soft hard) (false-if-exception (setrlimit 'core hard hard))))

(define cwd (getcwd))
(define child-args (cdr args))
(define pid #f)
(define stopping #f)

(for-each (lambda (sig)
            (sigaction sig (lambda (s)
                             (set! stopping #t)
                             (when pid (false-if-exception (kill pid s))))))
          (list SIGTERM SIGHUP SIGINT))

(define (spawn! bin)
  (note "start " bin " " (string-join child-args " ") " (pid " (number->string (getpid)) ", cwd " cwd ")")
  (let ((p (primitive-fork)))
    (when (zero? p)
      (catch #t
        (lambda ()
          (let ((port (open-file log-file "a")))
            (dup2 (fileno port) 1)
            (dup2 (fileno port) 2))
          (apply execl bin bin child-args))
        (lambda err
          (false-if-exception (note "could not run " bin ": " (object->string err)))
          (primitive-_exit 127))))
    p))

;; Poll: Guile runs a signal handler only between expressions, never while
;; a blocking waitpid holds the thread.
(define (wait-child p)
  (let wait ()
    (let ((r (catch 'system-error
               (lambda () (waitpid p WNOHANG))
               (lambda e (if (= EINTR (system-error-errno e)) '(0 . 0) (apply throw e))))))
      (if (zero? (car r))
          (begin (usleep 100000) (wait))
          (cdr r)))))

(define health-seconds
  (or (and=> (getenv "SEGEL_SESSION_HEALTH_S") string->number) 10))

(define (real bin) (or (false-if-exception (canonicalize-path bin)) bin))

(let run ((bin (real segel)) (good #f) (crashes '()))
  (let* ((started (current-time))
         (p (spawn! bin))
         (_ (set! pid p))
         (status (wait-child p))
         (now (current-time))
         (healthy? (>= (- now started) health-seconds))
         (code (status:exit-val status))
         (good (if (or healthy? (eqv? code restart-status)) bin good))
         (recent (filter (lambda (t) (> t (- now crash-window))) crashes))
         (sig (status:term-sig status)))
    (if code
        (note "segel " (number->string p) " exited with status " (number->string code))
        (let ((core? (not (zero? (logand status #x80)))))
          (note "segel " (number->string p) " killed by " (signal-name sig)
                (if core? ", core dumped" ", no core"))
          (keep-core! cwd started p)))
    (cond ((or (not restarts?) stopping (and code (zero? code)))
           (primitive-exit (or code (+ 128 sig))))
          ((and code (= code restart-status))
           (let ((next (real (newest-segel))))
             (note "segel asked to restart: starting " next)
             (setenv "SEGEL_RESTARTED" "upgrade")
             (run next good recent)))
          ((and good (not healthy?) (not (equal? bin good)))
           (note "segel " bin " failed within " (number->string health-seconds)
                 " s: rolling back to " good)
           (setenv "SEGEL_RESTARTED" "crash")
           (run good good (cons now recent)))
          ((and (not code) (< (length recent) (- crashes-max 1)))
           (let ((next (real (newest-segel))))
             (note "segel crashed: starting " next " (crash " (number->string (+ 1 (length recent))) " within a minute; the " (number->string crashes-max) "rd ends the session)")
             (setenv "SEGEL_RESTARTED" "crash")
             (run next good (cons now recent))))
          (else (primitive-exit (or code (+ 128 sig)))))))
