(define-module (engstrand features shepherd)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (engstrand packages assets)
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

;; TODO(T315): works around a previous login's Shepherd outliving it;
;; elogind linger (Guix bug 76998, PR 12720) makes it unnecessary; see
;; docs/shepherd-multi-login.html, then remove this service
;; and its requirement in home-forkexec-service and home-timer-service.
;; Stop a previous login's home Shepherd still serving this XDG_RUNTIME_DIR,
;; and wait for it to stop its services, before any of ours start (T312).
;; desktop/build/home/retire-shepherds.scm explains why. The work happens when
;; Shepherd loads this service's file, which precedes the start of every
;; service, including those that Guix's own Home services define and that do
;; not require this one (dbus, pipewire, wireplumber, pipewire-pulseaudio).
;; Started as a one-shot, it does nothing more. Only a Shepherd retires: a
;; check that loads the configuration in plain Guile leaves the live one be.
(define %retire-stale-shepherds-service
  (shepherd-service
   (provision '(retire-stale-shepherds))
   (documentation "Stop older home Shepherds still serving this XDG_RUNTIME_DIR.")
   (one-shot? #t)
   (modules (cons* '(ice-9 textual-ports) '(srfi srfi-1) %default-modules))
   (start
    #~(begin
        (when (and (getenv "XDG_RUNTIME_DIR")
                   (any (lambda (arg) (string-suffix? "/bin/shepherd" arg))
                        (string-split (call-with-input-file "/proc/self/cmdline" get-string-all)
                                      #\nul)))
          ((primitive-load #$(package-asset "desktop/build/home/retire-shepherds.scm"))
           (getenv "XDG_RUNTIME_DIR")))
        (const #t)))))

(define* (home-forkexec-service name command documentation
                                #:key
                                (requirement '())
                                (aliases '())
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
profiles on PATH and logs at ~/.local/state/NAME.log. ALIASES are further names
it provides, such as a renamed service's old name, so that the running old
service is replaced when it stops."
  (let ((log (string-append "~/.local/state/" (symbol->string name) ".log")))
    (shepherd-service
     (provision (cons name aliases))
     ;; TODO(T315): drop retire-stale-shepherds once elogind linger is on; see
     ;; docs/shepherd-multi-login.html.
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
     ;; TODO(T315): drop retire-stale-shepherds once elogind linger is on; see
     ;; docs/shepherd-multi-login.html.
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
