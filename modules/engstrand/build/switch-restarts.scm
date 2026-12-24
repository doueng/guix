;; Restart the system services a switch left running code from the generation before.
;; %restart-order in (engstrand system activate) names them.

(define-module (engstrand build switch-restarts)
  #:use-module (gnu services herd)
  #:use-module (ice-9 ftw)
  #:use-module (ice-9 match)
  #:use-module (ice-9 regex)
  #:use-module (ice-9 textual-ports)
  #:use-module (srfi srfi-1)
  #:use-module (srfi srfi-34)
  #:export (%root
            due
            write-state
            attempt
            restart-all))

;; Where key files and the /proc that shows segel are looked for: a test's own directory.
(define %root (make-parameter ""))

(define-syntax-rule (attempt exp)
  "EXP's value, or a string saying why it raised."
  (guard (c (#t (string-append "error: " (object->string c)))) exp))

(define (read-file file)
  (or (false-if-exception (call-with-input-file file get-string-all)) ""))

(define (command proc pid)
  "PID's arguments, joined by spaces: Guile's regexps end at a NUL."
  (string-map (lambda (c) (if (char=? c #\nul) #\space c))
              (read-file (string-append proc "/" (number->string pid) "/cmdline"))))

(define (store-items str)
  (map match:substring
       (list-matches "/gnu/store/[0-9a-z]{32}-[^/ \"'=:]+" str)))

(define (live-pid name)
  "The process of service NAME, or #f."
  (match (attempt (current-service name))
    ((? live-service? s)
     (match (live-service-running s)
       (('process _ ...) (and=> (assq-ref (cdr (live-service-running s)) 'id) car))
       ((? integer? pid) pid)
       (_ #f)))
    (_ #f)))

(define (old? pid definition)
  "Whether PID's command names a store item that the service file DEFINITION does not."
  (let ((text (read-file definition)))
    (any (lambda (item) (not (string-contains text item)))
         (store-items (command "/proc" pid)))))

;; A target is (NAME DEFINITION KEY): KEY is #f, or a file without which NAME cannot run.
(define (due? target)
  (match target
    ((name definition key)
     (match (live-pid name)
       (#f (and key (file-exists? (string-append (%root) key))))
       (pid (old? pid definition))))))

(define (due targets) (filter due? targets))

(define (write-state file state services)
  "Write FILE as EDN for make switch and make status, which run unprivileged. SERVICES maps
each service to restart to its result, #f until it has one."
  (let ((tmp (string-append file ".tmp")))
    (call-with-output-file tmp
      (lambda (port)
        (format port "{:state :~a :services {~a}}~%" state
                (string-join (map (match-lambda ((name . result) (format #f "~s ~a" (symbol->string name)
                                                                   (if result (object->string result) "nil"))))
                                  services)
                             " "))))
    (chmod tmp #o644)
    (rename-file tmp file)))

(define (restart name definition)
  "Restart NAME and return \"ok\" once its new process has stayed up, else why not."
  (let ((said (attempt (begin
                         ;; Shepherd refuses to start a service its respawn limit disabled.
                         (with-shepherd-action name ('enable) _ #t)
                         (if (live-pid name) (restart-service name) (start-service name))))))
    (sleep 2)
    (let ((pid (live-pid name)))
      (sleep 2)
      (cond ((string? said) said)
            ((not pid) "it did not start")
            ((not (eqv? pid (live-pid name))) "it did not stay up")
            ((old? pid definition) "it came back on the old build")
            (else "ok")))))

(define (overlay-would-go?)
  "Whether the session's segel runs a build that biogate no longer pins (--sao-exe). biogate
checks the pin when segel connects, so a restarted biogate would refuse this one, and Touch ID
prompts would come without the overlay that says what they approve."
  (define (real file) (false-if-exception (canonicalize-path file)))
  (define proc (string-append (%root) "/proc"))
  (define pins
    (filter-map (lambda (system) (real (string-append (%root) "/run/" system "/profile/bin/segel")))
                '("current-system" "booted-system")))
  (any (lambda (pid)
         (let ((exe (false-if-exception (readlink (string-append proc "/" pid "/exe")))))
           (and exe
                (string=? "segel" (basename exe))
                ;; The session's segel takes no arguments; the greeter, a headless one and segel ctl do.
                (= 1 (length (string-tokenize (command proc (string->number pid)))))
                (not (member exe pins)))))
       (or (scandir proc string->number) '())))

(define (wait-for-exit pid seconds)
  (let loop ((n seconds))
    (when (and (positive? n) (file-exists? (string-append "/proc/" pid)))
      (sleep 1)
      (loop (- n 1)))))

(define (restart-all targets state-file activation)
  "Restart those of TARGETS that are due, in order. ACTIVATION is the pid of the program that
asked, whose caller may be cap-execd: restarting that before it answered make switch would fail
a switch that worked."
  (wait-for-exit activation 60)
  (sleep 2)
  (let loop ((targets (due targets)) (results '()))
    (define (note state)
      (write-state state-file state
                   (append (map (lambda (target) (cons (first target) #f)) targets) results)))
    (match targets
      (() (note 'done))
      (((and target (name definition _)) . rest)
       (cond ((not (due? target)) (loop rest results))
             ((and (eq? name 'biogate) (overlay-would-go?))
              (note 'waiting)
              (sleep 5)
              (loop targets results))
             (else
              (note 'running)
              (loop rest (acons name (restart name definition) results))))))))
