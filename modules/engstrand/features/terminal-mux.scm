(define-module (engstrand features terminal-mux)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages jjui)
  #:use-module (engstrand packages jujutsu)
  #:use-module (engstrand packages kaj)
  #:use-module (gnu packages base)
  #:use-module (gnu packages bash)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:export (stop-kaj-servers feature-familiar-terminal-mux))

;; A procedure of the directory holding each user's XDG_RUNTIME_DIR by uid. It asks every
;; kaj there to quit, so it writes its checkpoint (~/.local/state/kaj/checkpoint.edn) and
;; skal values, and waits up to 5 s. kaj answers only its own user, so `kaj ctl` runs as
;; that user. It exits 0 even for a command the server does not know, so only an ok reply
;; counts; without one the server gets SIGTERM, which takes the same way out. A pid now
;; held by another program is left alone.
(define stop-kaj-servers
  #~(lambda (run-user)
      (use-modules (ice-9 ftw) (ice-9 textual-ports) (srfi srfi-1))
      (define (first-line file)
        (false-if-exception (string-trim-both (call-with-input-file file get-string-all))))
      (define (kaj? pid)
        (equal? "kaj" (first-line (string-append "/proc/" (number->string pid) "/comm"))))
      (define (wait-gone pids seconds)
        (let loop ((i (* 10 seconds)))
          (let ((left (filter kaj? pids)))
            (if (or (null? left) (zero? i))
                left
                (begin (sleep 1/10) (loop (- i 1)))))))
      (define (quit! uid)
        (let* ((dir (string-append run-user "/" uid))
               (pid (string->number (or (first-line (string-append dir "/kaj/kaj.pid")) "")))
               (user (false-if-exception (getpwuid (string->number uid)))))
          (and pid (> pid 1) (kaj? pid)
               (begin
                 (unless (and user
                              (eqv? 0 (false-if-exception
                                       (spawn-command
                                        (list #$(file-append bash-minimal "/bin/sh") "-c"
                                              (string-append
                                               #$(file-append coreutils "/bin/timeout")
                                               " 2 \"$0\" ctl quit | "
                                               #$(file-append grep "/bin/grep")
                                               " -q '\"ok\":true'")
                                              (string-append (passwd:dir user)
                                                             "/.guix-home/profile/bin/kaj"))
                                        #:user (passwd:name user)
                                        #:environment-variables
                                        (list (string-append "XDG_RUNTIME_DIR=" dir))))))
                   (false-if-exception (kill pid SIGTERM)))
                 pid))))
      (wait-gone (filter-map quit! (or (scandir run-user string->number) '())) 5)))

(define %kaj-save-service
  (simple-service 'familiar-kaj-save shepherd-root-service-type
    (list (shepherd-service
           (provision '(kaj-save))
           (requirement '(user-processes))
           (documentation "Quit kaj before user-processes kills its shells, so checkpoints flush.")
           (start #~(const #t))
           (stop #~(lambda _
                     (#$stop-kaj-servers "/run/user")
                     #f))))))

(define (feature-familiar-terminal-mux)
  (feature-package-set
   'familiar-terminal-mux
   #:home-packages (list kaj jjui jujutsu)
   #:system-services (list %kaj-save-service)))
