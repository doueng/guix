;; Retire a previous login's home Shepherd before this one starts anything
;; (T312).
;;
;; TODO(T315): elogind linger (Guix bug 76998, PR 12720) makes this
;; unnecessary; see docs/shepherd-multi-login.html, then remove with
;; retire-shepherds-test.bb and %retire-stale-shepherds-service.
;;
;; A home Shepherd can outlive its login: when elogind detaches the
;; /run/user/UID tmpfs instead of unlinking the socket, its inotify watch never
;; fires, and the next login starts a second Shepherd on the same
;; XDG_RUNTIME_DIR. Its services then clash with the first one's: ports and
;; locks are held, and a service that unlinks its socket file when it stops
;; deletes the new copy's. At a quick re-login the old Shepherd's pipewire
;; removed the new pipewire-0 and pulse/native, so the session had no sound,
;; and its dbus-daemon removed the new bus (T311).
;;
;; Loading this file returns a procedure of RUNTIME, an XDG_RUNTIME_DIR. It
;; sends SIGTERM to this user's other Shepherds whose environment has that
;; XDG_RUNTIME_DIR, so each stops its services, waits until they have exited
;; or TIMEOUT seconds have passed, and returns their pids. Only the Shepherd
;; that owns the live socket is reachable, so the others are stale by
;; definition.
;;
;; modules/engstrand/features/shepherd.scm calls it while Shepherd loads its
;; configuration, before any service starts; retire-shepherds-test.bb in this
;; directory tests it against real Shepherds.

(use-modules (ice-9 textual-ports)
             (srfi srfi-1))

(lambda* (runtime #:key (timeout 40))
  (define wanted (string-append "XDG_RUNTIME_DIR=" runtime))

  (define (pids)
    (let ((dir (opendir "/proc")))
      (let loop ((acc '()))
        (let ((entry (readdir dir)))
          (cond ((eof-object? entry) (closedir dir) acc)
                ((string->number entry) => (lambda (pid) (loop (cons pid acc))))
                (else (loop acc)))))))

  (define (fields pid file)
    (catch #t
      (lambda ()
        (string-split (call-with-input-file (format #f "/proc/~a/~a" pid file)
                        get-string-all)
                      #\nul))
      (const '())))

  ;; A zombie has an empty cmdline, so a Shepherd stops matching once it has
  ;; exited, even before anything reaps it.
  (define (shepherd? pid)
    (and (any (lambda (arg) (string-suffix? "/bin/shepherd" arg))
              (fields pid "cmdline"))
         (catch #t
           (lambda () (= (getuid) (stat:uid (stat (format #f "/proc/~a" pid)))))
           (const #f))
         (member wanted (fields pid "environ"))
         #t))

  (let ((stale (filter (lambda (pid) (and (not (= pid (getpid))) (shepherd? pid)))
                       (pids))))
    (for-each (lambda (pid)
                (format #t "Stopping stale home Shepherd ~a.~%" pid)
                (false-if-exception (kill pid SIGTERM)))
              stale)
    ;; SIGTERM makes a Shepherd stop its services before it exits, but only
    ;; once services it is still starting have started or failed: on T312's
    ;; re-login the old one waited 16 s for socratic-serve first.
    (let wait ((tries (* timeout 10)))
      (when (any shepherd? stale)
        (if (positive? tries)
            (begin (usleep 100000) (wait (- tries 1)))
            (format #t "Stale home Shepherds still running after ~as: ~a.~%"
                    timeout (filter shepherd? stale)))))
    stale))
