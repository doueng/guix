(define-module (engstrand features shepherd)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:export (home-forkexec-service
            home-timer-service
            %retire-stale-shepherds-service))

;; Expand a leading "~/" against HOME at Shepherd runtime; leave store paths
;; and plain strings untouched.
(define (expand-home-gexp item)
  #~(let ((s #$item))
      (if (string-prefix? "~/" s)
          (string-append home (substring s 1))
          s)))

(define (env-gexp extra-path extra-env strip-prefixes)
  (let ((prefixes (cons "PATH=" strip-prefixes)))
    #~(let ((path (string-join
                   (append (list #$@(map expand-home-gexp extra-path))
                           (list (string-append home "/.guix-home/profile/bin")
                                 "/run/current-system/profile/bin"))
                   ":")))
        (append (list (string-append "PATH=" path))
                (list #$@(map (lambda (pair)
                                #~(string-append #$(car pair) "="
                                                 #$(expand-home-gexp (cdr pair))))
                              extra-env))
                (filter (lambda (variable)
                          (not (any (lambda (prefix)
                                      (string-prefix? prefix variable))
                                    '#$prefixes)))
                        (default-environment-variables))))))

;; A home Shepherd can outlive its runtime dir: when elogind detaches the
;; /run/user/UID tmpfs instead of unlinking the socket, Shepherd's inotify
;; watch never fires, and the next login starts a second Shepherd whose
;; services then fail on the ports and locks the first one's still hold.
;; This one-shot stops every other home Shepherd of this user serving the same
;; XDG_RUNTIME_DIR, and waits for it to stop its services, before any of ours
;; start.  Only the Shepherd that owns the live socket is reachable, so the
;; others are stale by definition.
(define %retire-stale-shepherds-service
  (shepherd-service
   (provision '(retire-stale-shepherds))
   (documentation "Stop older home Shepherds still serving this XDG_RUNTIME_DIR.")
   (one-shot? #t)
   (modules (cons* '(ice-9 ftw) '(ice-9 textual-ports) '(srfi srfi-1)
                   %default-modules))
   (start
    #~(lambda _
        (define runtime
          (string-append "XDG_RUNTIME_DIR=" (or (getenv "XDG_RUNTIME_DIR") "")))
        (define (proc pid file) (string-append "/proc/" pid "/" file))
        (define (fields pid file)
          (catch #t
            (lambda ()
              (string-split (call-with-input-file (proc pid file) get-string-all)
                            #\nul))
            (const '())))
        (define (stale? pid)
          (and (not (= (string->number pid) (getpid)))
               (false-if-exception (= (stat:uid (stat (proc pid ""))) (getuid)))
               (any (lambda (arg) (string-suffix? "/bin/shepherd" arg))
                    (fields pid "cmdline"))
               (member runtime (fields pid "environ"))))
        (let ((stale (filter stale? (or (scandir "/proc" string->number) '()))))
          (for-each (lambda (pid)
                      (format #t "Stopping stale home Shepherd ~a.~%" pid)
                      (false-if-exception (kill (string->number pid) SIGTERM)))
                    stale)
          ;; SIGTERM makes it stop its services first; give it 10 seconds.
          (let wait ((tries 50))
            (when (and (> tries 0)
                       (any (lambda (pid) (file-exists? (proc pid ""))) stale))
              ((@ (fibers) sleep) 0.2)
              (wait (- tries 1)))))
        #t))))

(define* (home-forkexec-service name command documentation
                                #:key
                                (requirement '())
                                (auto-start? #t)
                                (respawn? #t)
                                (respawn-limit #~'(5 . 60))
                                (respawn-delay 2)
                                (extra-path '())
                                (extra-env '())
                                (strip-prefixes '())
                                (directory #f)
                                (create-directory? #f))
  "Return a Home Shepherd service for NAME running COMMAND with Home and system
profiles on PATH and logs at ~/.local/state/NAME.log."
  (let ((log (string-append "~/.local/state/" (symbol->string name) ".log")))
    (shepherd-service
     (provision (list name))
     (requirement (cons 'retire-stale-shepherds requirement))
     (documentation documentation)
     ;; env-gexp's filter calls SRFI-1 any when the service file loads (T303).
     (modules (cons '(srfi srfi-1) %default-modules))
     (auto-start? auto-start?)
     (respawn? respawn?)
     (respawn-limit respawn-limit)
     (respawn-delay respawn-delay)
     (start #~(let ((home (getenv "HOME")))
                (let ((ctor (make-forkexec-constructor
                             (list #$@(map expand-home-gexp command))
                             #$@(if directory
                                    (list #:directory (expand-home-gexp directory))
                                    '())
                             #:environment-variables #$(env-gexp extra-path extra-env strip-prefixes)
                             #:log-file #$(expand-home-gexp log))))
                  #$(if (and directory create-directory?)
                        #~(lambda args
                            (let ensure ((dir #$(expand-home-gexp directory)))
                              (unless (file-exists? dir)
                                (ensure (dirname dir))
                                (mkdir dir)))
                            (apply ctor args))
                        #~ctor))))
     (stop #~(make-kill-destructor)))))

(define* (home-timer-service name cron command documentation
                             #:key
                             (requirement '())
                             (max-duration 120)
                             (wait-for-termination? #t)
                             (extra-path '())
                             (extra-env '())
                             (strip-prefixes '()))
  "Return a Home Shepherd timer service for NAME running COMMAND on CRON with
Home and system profiles on PATH and logs at ~/.local/state/NAME.log."
  (let ((log (string-append "~/.local/state/" (symbol->string name) ".log")))
    (shepherd-service
     (provision (list name))
     (requirement (cons 'retire-stale-shepherds requirement))
     (documentation documentation)
     (modules (cons* '(shepherd service timer) '(srfi srfi-1) %default-modules))
     (start #~(let ((home (getenv "HOME")))
                (make-timer-constructor
                 (cron-string->calendar-event #$cron)
                 (command (list #$@(map expand-home-gexp command))
                          #:environment-variables #$(env-gexp extra-path extra-env strip-prefixes))
                 #:log-file #$(expand-home-gexp log)
                 #:max-duration #$max-duration
                 #:wait-for-termination? #$wait-for-termination?)))
     (stop #~(make-timer-destructor))
     (actions (list shepherd-trigger-action)))))
