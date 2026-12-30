(use-modules (ice-9 rdelim)
             (ice-9 regex)
             (ice-9 textual-ports)
             (srfi srfi-1))

(define argv (cdr (command-line)))
(define before-exec (or (and=> (member "--" argv) (lambda (tail) (list-head argv (- (length argv) (length tail))))) argv))
(define greetd (or (and=> (member "--" argv) cdr) '()))

(define (arg name default)
  (let ((tail (member name before-exec)))
    (if (and tail (pair? (cdr tail))) (cadr tail) default)))

(define root (arg "--root" ""))
(define base (arg "--base" #f))
(define out (arg "--out" #f))
(define token (arg "--token" #f))
(define max-age (string->number (arg "--max-age" "900")))
(define login-token (arg "--login-token" #f))
(define login-max-age (string->number (arg "--login-max-age" "60")))
(define user (arg "--user" #f))
(define session-command (arg "--command" #f))
(define autologin? (string=? "on" (arg "--autologin" "on")))
(define ready-timeout (string->number (arg "--ready-timeout" "60")))
(define ready-command (arg "--ready-command" #f))

(define (say . xs)
  (display (string-append "greetd-start: "
                          (string-join (map (lambda (x) (if (string? x) x (object->string x))) xs) " ")))
  (newline)
  (force-output))

(define (read-file f)
  (catch #t (lambda () (call-with-input-file f get-string-all)) (const #f)))

(define (boot-id)
  (let* ((text (read-file (string-append root "/proc/sys/kernel/random/boot_id")))
         (id (and text (string-trim-both text))))
    ;; An empty id would differ from every token's and pass for a reboot.
    (and id (string-match "^[0-9a-f-]+$" id) id)))

;; MINTED is which boot TOKEN must come from: 'last-boot proves the reboot
;; happened, 'this-boot that a same-boot login is not replayed after one.
(define (token-verdict token max-age minted)
  (let ((st (catch #t (lambda () (lstat token)) (const #f))))
    (cond
     ((not st) '(#f . "no token"))
     (else
      (let ((text (and (eq? 'regular (stat:type st)) (read-file token)))
            (deleted (catch #t (lambda () (delete-file token) #t) (const #f))))
        (define m (and text (string-match "^([0-9]+) ([0-9a-f-]+)[ \n]*$" text)))
        (define written (and m (string->number (match:substring m 1))))
        (define age (and written (- (current-time) written)))
        (define this-boot (boot-id))
        (define from-this-boot? (and m (equal? (match:substring m 2) this-boot)))
        (cond
         ((not deleted) '(#f . "token could not be deleted, so it could be reused"))
         ((not (eq? 'regular (stat:type st))) '(#f . "token is not a regular file"))
         ((not (eqv? (stat:uid st) (geteuid))) '(#f . "token has the wrong owner"))
         ((not (zero? (logand (stat:perms st) #o022))) '(#f . "token is writable by others"))
         ((not m) '(#f . "token is malformed"))
         ((not this-boot) '(#f . "this boot's id is unreadable"))
         ((and (eq? minted 'last-boot) from-this-boot?)
          '(#f . "token is from this boot: the reboot did not happen"))
         ((and (eq? minted 'this-boot) (not from-this-boot?))
          '(#f . "token is from another boot"))
         ((< age 0) '(#f . "token is from the future: clock is wrong"))
         ((> age max-age) (cons #f (string-append "token expired: " (number->string age) " s old")))
         (else (cons #t (string-append "token valid: " (number->string age) " s old")))))))))

(define (wait-ready!)
  (when ready-command
    (let loop ((left ready-timeout))
      (cond
       ((eqv? 0 (status:exit-val (system* ready-command))) (say "ready"))
       ((<= left 0) (say "not ready after" ready-timeout "s; logging in anyway"))
       (else (sleep 1) (loop (1- left)))))))

(define (toml-string s)
  (string-append "\""
                 (regexp-substitute/global #f "[\\\"]" s 'pre (lambda (m) (string-append "\\" (match:substring m))) 'post)
                 "\""))

(define (write-config! autologin)
  (let ((tmp (string-append out ".tmp")))
    (call-with-output-file tmp
      (lambda (port)
        (display (or (read-file base) (error "cannot read" base)) port)
        (when autologin
          (display (string-append "[initial_session]\nuser = " (toml-string user)
                                  "\ncommand = " (toml-string session-command) "\n")
                   port))))
    (chmod tmp #o600)
    (rename-file tmp out)))

;; greetd runs [initial_session] only while this file is missing, and the greeter
;; now on screen made it.
(define (forget-first-run!)
  (let ((runfile (string-append root "/run/greetd.run")))
    (when (file-exists? runfile) (delete-file runfile))))

(define config
  (catch #t
    (lambda ()
      (let* ((reboot (token-verdict token max-age 'last-boot))
             (login (token-verdict login-token login-max-age 'this-boot))
             (valid? (or (car reboot) (car login)))
             (autologin (and valid? autologin?)))
        (say "reboot:" (cdr reboot))
        (say "login:" (cdr login))
        (say (cond (autologin "-> one auto-login")
                   (valid? "-> auto-login is off: greeter")
                   (else "-> greeter")))
        ;; A login token came over the tailnet, so Tailscale is already up.
        (when (and autologin (not (car login))) (wait-ready!))
        (write-config! autologin)
        (when autologin (forget-first-run!))
        out))
    (lambda (key . args)
      (say "failed:" key args "-> greeter on" base)
      base)))

(unless (null? greetd)
  (execl (car greetd) (car greetd) "-c" config))
