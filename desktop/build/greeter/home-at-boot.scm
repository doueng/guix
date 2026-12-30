;; Usage: guile home-at-boot.scm [--root DIR] [--timeout SECONDS]
;; Starts the user's Home Shepherd before anyone logs in, so its services (the
;; Agents phone app) answer while the laptop sits on the login screen. Runs as
;; the user; the first login then finds on-first-login's flag and starts nothing.
(define argv (cdr (command-line)))
(define (arg name default)
  (let ((tail (member name argv)))
    (if (and tail (pair? (cdr tail))) (cadr tail) default)))

(define root (arg "--root" ""))
(define timeout (string->number (arg "--timeout" "30")))
(define runtime-dir (string-append root "/run/user/" (number->string (getuid))))
(define home-environment (string-append (getenv "HOME") "/.guix-home"))
(define first-login (string-append home-environment "/on-first-login"))
(define socket (string-append runtime-dir "/shepherd/socket"))

(define (say . message)
  (display (string-append "home-at-boot: " (string-concatenate message) "\n"))
  (force-output))

(define (finish code . message)
  (apply say message)
  (exit code))

(define (wait-for ready?)
  (let loop ((tries (* 5 timeout)))
    (cond ((ready?) #t)
          ((<= tries 0) #f)
          (else (usleep 200000) (loop (1- tries))))))

;; Owned, not merely present: elogind makes the directory as root and then mounts
;; the user's tmpfs over it, which would hide a socket made in between.
(define (login-ready?)
  (let ((st (stat runtime-dir #f)))
    (and st (= (stat:uid st) (getuid)) (access? first-login X_OK))))

;; A login gets /etc/environment from pam_env; without it PipeWire has no
;; ALSA_CONFIG_UCM2 and TLS clients no SSL_CERT_FILE.
(define login-script
  "set -a; [ -f \"$1/etc/environment\" ] && . \"$1/etc/environment\"; set +a
. \"$1/etc/profile\"
HOME_ENVIRONMENT=$2
. \"$2/setup-environment\"
unset HOME_ENVIRONMENT
exec \"$2/on-first-login\"")

(unless (login-ready?)
  (say "waiting for " runtime-dir " and " first-login))
(unless (wait-for login-ready?)
  (finish 1 "no " runtime-dir " or " first-login " after " (number->string timeout) " s"))
(when (file-exists? socket)
  (finish 0 "Home Shepherd is already up"))
(setenv "XDG_RUNTIME_DIR" runtime-dir)
(setenv "DBUS_SESSION_BUS_ADDRESS" (string-append "unix:path=" runtime-dir "/bus"))
(system* "bash" "-c" login-script "home-at-boot" root home-environment)
(if (wait-for (lambda () (file-exists? socket)))
    (finish 0 "Home Shepherd is up")
    (finish 1 "on-first-login ran, but there is no Home Shepherd on " socket))
