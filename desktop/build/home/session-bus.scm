;; Clear the way for a login's session bus (T311).
;;
;; TODO(T315): elogind linger (Guix bug 76998, PR 12720) makes this
;; unnecessary; see docs/shepherd-multi-login.html, then remove with
;; session-bus-test.bb and home-session-dbus-service-type.
;;
;; Every login's Home Shepherd runs dbus-daemon on the same address,
;; unix:path=$XDG_RUNTIME_DIR/bus. At a quick re-login the previous login's
;; Shepherd can still be stopping when the new one starts its bus, and
;; dbus-daemon deletes its socket file when it exits on SIGTERM. The old daemon
;; then deleted the new daemon's socket: the new bus kept running, but no new
;; program could reach it, and flatpak Chrome would not start from the launcher.
;;
;; Loading this file returns a procedure of SOCKET, the bus's socket path. It
;; kills, with SIGKILL so they delete nothing, this user's other dbus-daemons
;; listening on SOCKET, waits up to a second for them to exit, and returns their
;; pids. Only an overlapping login has one: a second login in the same runtime
;; directory starts no Shepherd (on-first-login-executed).
;;
;; modules/engstrand/features/desktop.scm loads it in the dbus service's start;
;; desktop/build/home/session-bus-test.bb tests it against real daemons.

(use-modules (ice-9 textual-ports)
             (srfi srfi-1))

(lambda (socket)
  (define address (string-append "--address=unix:path=" socket))

  (define (pids)
    (let ((dir (opendir "/proc")))
      (let loop ((acc '()))
        (let ((entry (readdir dir)))
          (cond ((eof-object? entry) (closedir dir) acc)
                ((string->number entry) => (lambda (pid) (loop (cons pid acc))))
                (else (loop acc)))))))

  (define (argv pid)
    (catch #t
      (lambda ()
        (string-split (call-with-input-file (format #f "/proc/~a/cmdline" pid) get-string-all)
                      #\nul))
      (const '())))

  ;; A zombie has an empty cmdline, so a killed daemon stops matching once it
  ;; has exited, even before its Shepherd reaps it.
  (define (on-socket? pid)
    (let ((args (argv pid)))
      (and (pair? args)
           (string-suffix? "dbus-daemon" (car args))
           (member address args)
           (catch #t
             (lambda () (= (getuid) (stat:uid (stat (format #f "/proc/~a" pid)))))
             (const #f)))))

  (let ((stale (filter (lambda (pid) (and (not (= pid (getpid))) (on-socket? pid)))
                       (pids))))
    (for-each (lambda (pid) (false-if-exception (kill pid SIGKILL))) stale)
    (let wait ((tries 20))
      (when (and (positive? tries) (any on-socket? stale))
        (usleep 50000)
        (wait (- tries 1))))
    stale))
