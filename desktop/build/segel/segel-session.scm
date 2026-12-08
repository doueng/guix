;; segel's login session wrapper (T311): leaves evidence when segel ends.
;;
;; usage: guile --no-auto-compile segel-session.scm SEGEL [ARG...]
;;
;; A segel login once ended a second after Chrome started, with no trace: the
;; session's core limit is 0, the display manager overwrote its session log at
;; the next login, and segel's own log was missing. This runs SEGEL as a child and appends
;; to $XDG_STATE_HOME/segel/session.log its start, its stderr, and how it ended
;; (exit status, or signal and whether it dumped core). Core dumps are enabled
;; (soft limit raised to the hard one); a core SEGEL leaves in the working
;; directory (kernel.core_pattern is core) moves to
;; $XDG_STATE_HOME/segel/core-TIME-PID, keeping the newest three. SIGTERM, SIGHUP
;; and SIGINT go on to SEGEL, and the wrapper exits as SEGEL did.
;;
;; modules/engstrand/packages/segel.scm points segel.desktop at it;
;; desktop/build/segel/session-test.bb tests it.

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

;; Cores are as large as segel's heap; keep the newest three.
(define (prune-cores!)
  (let* ((cores (filter (lambda (f) (string-prefix? "core-" f))
                        (or (scandir state) '())))
         (old (drop (sort cores string>?) (min 3 (length cores)))))
    (for-each (lambda (f) (false-if-exception (delete-file (string-append state "/" f)))) old)))

(define (keep-core! cwd started pid)
  (let ((core (find (lambda (f) (and (file-exists? f) (>= (stat:mtime (stat f)) started)))
                    (list (string-append cwd "/core")
                          (string-append cwd "/core." (number->string pid))))))
    (when core
      (let ((dest (string-append state "/core-"
                                 (strftime "%Y%m%d-%H%M%S" (localtime started))
                                 "-" (number->string pid))))
        (catch #t
          (lambda () (rename-file core dest))
          (lambda _ (copy-file core dest) (delete-file core)))
        (prune-cores!)
        (note "core saved: " dest " (binary " segel ")")))))

(call-with-values (lambda () (getrlimit 'core))
  (lambda (soft hard) (false-if-exception (setrlimit 'core hard hard))))

(define cwd (getcwd))
(define started (current-time))
(note "start " (string-join args " ") " (pid " (number->string (getpid)) ", cwd " cwd ")")

(define pid (primitive-fork))
(when (zero? pid)
  (catch #t
    (lambda ()
      (let ((port (open-file log-file "a")))
        (dup2 (fileno port) 1)
        (dup2 (fileno port) 2))
      (apply execl segel args))
    (lambda err
      (false-if-exception (note "could not run " segel ": " (object->string err)))
      (primitive-_exit 127))))

(for-each (lambda (sig) (sigaction sig (lambda (s) (false-if-exception (kill pid s)))))
          (list SIGTERM SIGHUP SIGINT))

;; Poll: Guile runs a signal handler only between expressions, never while
;; a blocking waitpid holds the thread.
(define status
  (let wait ()
    (let ((r (catch 'system-error
               (lambda () (waitpid pid WNOHANG))
               (lambda e (if (= EINTR (system-error-errno e)) '(0 . 0) (apply throw e))))))
      (if (zero? (car r))
          (begin (usleep 100000) (wait))
          (cdr r)))))

(cond ((status:exit-val status)
       => (lambda (code)
            (note "segel " (number->string pid) " exited with status " (number->string code))
            (primitive-exit code)))
      (else
       (let ((sig (status:term-sig status))
             (core? (not (zero? (logand status #x80)))))
         (note "segel " (number->string pid) " killed by " (signal-name sig)
               (if core? ", core dumped" ", no core"))
         (keep-core! cwd started pid)
         (primitive-exit (+ 128 sig)))))
