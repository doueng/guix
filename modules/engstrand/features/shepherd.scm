(define-module (engstrand features shepherd)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:export (home-forkexec-service
            home-timer-service))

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

(define* (home-forkexec-service name command documentation
                                #:key
                                (requirement '())
                                (aliases '())
                                (auto-start? #t)
                                (precheck #f)
                                (respawn? #t)
                                (respawn-limit #~'(5 . 60))
                                (respawn-delay 2)
                                (extra-path '())
                                (extra-env '())
                                (strip-prefixes '())
                                (directory #f)
                                (create-directory? #f))
  "Return a Home Shepherd service for NAME running COMMAND with Home and system
profiles on PATH and logs at ~/.local/state/NAME.log.  ALIASES are extra
provisioned names.  When the command PRECHECK exits nonzero, the service fails
to start and stays stopped, where a COMMAND that exits is respawned."
  (let ((log (string-append "~/.local/state/" (symbol->string name) ".log")))
    (shepherd-service
     (provision (cons name aliases))
     (requirement requirement)
     (documentation documentation)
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
                  #$(cond
                     (precheck
                      #~(lambda args
                          (and (zero? (system* #$@(map expand-home-gexp precheck)))
                               (apply ctor args))))
                     ((and directory create-directory?)
                      #~(lambda args
                          (let ensure ((dir #$(expand-home-gexp directory)))
                            (unless (file-exists? dir)
                              (ensure (dirname dir))
                              (mkdir dir)))
                          (apply ctor args)))
                     (else #~ctor)))))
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
     (requirement requirement)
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
