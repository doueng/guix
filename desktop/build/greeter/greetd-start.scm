;; greetd's start (T444): write greetd's config, with a one-shot auto-login
;; when a remote reboot armed one, then exec greetd on it.
;;
;; The root helper (desktop/build/root-helper/root-helper.scm) arms the
;; auto-login before a reboot that the phone or SSH asked for: it writes
;; TOKEN, root's and mode 0600, holding "SECONDS BOOT-ID": when it was
;; written and the boot it was written in.  This uses it up: it is deleted
;; before anything else, and the config gets greetd's [initial_session], a
;; login without a password, only when the token was
;;
;;   - a regular file (not a link) owned by this process's user, writable by
;;     no one else;
;;   - written in an earlier boot, so a greetd restart after a failed reboot
;;     never logs in;
;;   - at most MAX-AGE seconds old and not from the future, so a stale token
;;     or a wrong clock falls back to the greeter;
;;   - deleted, so it is used once: a respawn, a crash or the next boot gets
;;     the greeter.
;;
;; Anything else, or --autologin off, writes BASE unchanged: the greeter.
;; With a valid token it first waits up to READY-TIMEOUT seconds for
;; READY-COMMAND (Tailscale up) to succeed, so the session's services start
;; reachable, and logs in either way.
;;
;; guile greetd-start.scm --base TOML --out TOML --token FILE --max-age S
;;       --user NAME --command CMD [--autologin on/off] [--root DIR]
;;       [--ready-timeout S] [--ready-command PROGRAM] [-- GREETD]
;; --root prefixes /proc for tests; without `-- GREETD` it only writes OUT.
;; GREETD runs as `GREETD -c OUT`, or `GREETD -c BASE` when this fails.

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
  (and=> (read-file (string-append root "/proc/sys/kernel/random/boot_id")) string-trim-both))

(define (token-verdict)
  "Use up TOKEN: delete it and say whether it allows one auto-login, as
(ok . why)."
  (let ((st (catch #t (lambda () (lstat token)) (const #f))))
    (cond
     ((not st) '(#f . "no token"))
     (else
      (let ((text (and (eq? 'regular (stat:type st)) (read-file token)))
            (deleted (catch #t (lambda () (delete-file token) #t) (const #f))))
        (define m (and text (string-match "^([0-9]+) ([0-9a-f-]+)[ \n]*$" text)))
        (define written (and m (string->number (match:substring m 1))))
        (define age (and written (- (current-time) written)))
        (cond
         ((not deleted) '(#f . "token could not be deleted, so it could be reused"))
         ((not (eq? 'regular (stat:type st))) '(#f . "token is not a regular file"))
         ((not (eqv? (stat:uid st) (geteuid))) '(#f . "token has the wrong owner"))
         ((not (zero? (logand (stat:perms st) #o022))) '(#f . "token is writable by others"))
         ((not m) '(#f . "token is malformed"))
         ((equal? (match:substring m 2) (boot-id)) '(#f . "token is from this boot: the reboot did not happen"))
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

;; Any failure here still starts greetd, on BASE: never no login screen.
(define config
  (catch #t
    (lambda ()
      (let* ((verdict (token-verdict))
             (autologin (and (car verdict) autologin?)))
        (say (cdr verdict) (cond (autologin "-> one auto-login")
                                 ((car verdict) "-> auto-login is off: greeter")
                                 (else "-> greeter")))
        (when autologin (wait-ready!))
        (write-config! autologin)
        out))
    (lambda (key . args)
      (say "failed:" key args "-> greeter on" base)
      base)))

(unless (null? greetd)
  (execl (car greetd) (car greetd) "-c" config))
