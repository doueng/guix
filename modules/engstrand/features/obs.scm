(define-module (engstrand features obs)
  #:use-module (engstrand features packages)
  #:use-module (gnu home services admin)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:export (feature-familiar-obs))

;; desktop/bin/obs samples memory, CPU, power and temperature once a minute
;; into ~/.local/state/obs/obs.db, for agents to query (T243). A timer holds no
;; memory between samples; a resident bb would hold about 25 MB.
(define %obs-collector-service
  (simple-service 'familiar-obs-collector home-shepherd-service-type
    (list (shepherd-service
           (provision '(obs-collector))
           (documentation "Sample the machine once a minute into ~/.local/state/obs/obs.db.")
           (modules (cons '(shepherd service timer) %default-modules))
           (start #~(let ((home (getenv "HOME")))
                      (make-timer-constructor
                       (cron-string->calendar-event "* * * * *")
                       (command (list (string-append home "/.guix-home/profile/bin/bb") "-Xmx32m"
                                      (string-append home "/.local/bin/obs") "collect")
                                #:environment-variables
                                (cons* (string-append "PATH=" home "/.guix-home/profile/bin"
                                                      ":/run/current-system/profile/bin")
                                       (filter (lambda (variable)
                                                 (not (string-prefix? "PATH=" variable)))
                                               (default-environment-variables))))
                       #:log-file (string-append home "/.local/state/obs-collector.log")
                       #:max-duration 50
                       #:wait-for-termination? #t)))
           (stop #~(make-timer-destructor))
           (actions (list shepherd-trigger-action))))))

(define (feature-familiar-obs)
  (feature-package-set
   'familiar-obs
   #:home-services
   (list %obs-collector-service
         ;; Home Shepherd logs grew unrotated (wireplumber.log reached 315 MB):
         ;; rotate every Home service's log weekly, compressed, as the system does.
         (service home-log-rotation-service-type))))
