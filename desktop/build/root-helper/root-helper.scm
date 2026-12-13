;; The root helper (T322): the few things the desktop needs root for, done for
;; one user only, from the store, so nothing the user can edit runs as root.
;;
;;   - Protect the varv super controller and the Router from earlyoom: their
;;     processes get oom_score_adj -500 (earlyoom's --avoid matches names only,
;;     and every varv process is called bb).
;;   - Run heavy jobs under a memory cap: a process of the user asks with an
;;     empty file REQUESTS/heavy-PID; the helper moves PID into its own child of
;;     the heavy cgroup, whose memory.max caps every heavy job together, so a
;;     runaway test hits its own OOM instead of the desktop's.
;;   - Copy the lines of root-only system logs that say something about
;;     offload, DNS or earlyoom into one log the user can read.
;;   - Snapshot dma-buf and KMS state from debugfs (T361): an empty file
;;     REQUESTS/dmabuf-snapshot makes it copy dma_buf/bufinfo and every
;;     dri/*/state, read-only, to /run/root-helper/out/dmabuf-snapshot.txt,
;;     the user's and mode 0600.  debugfs itself stays root-only.
;;   - Reboot (T444): an empty file REQUESTS/reboot, from the phone app or
;;     `ssh asahi-guix touch /run/root-helper/requests/reboot`, arms a one-shot
;;     auto-login and reboots.  The token, AUTOLOGIN-TOKEN, is root's, mode
;;     0600, and holds "SECONDS BOOT-ID"; greetd's start uses it up
;;     (desktop/build/greeter/greetd-start.scm).  At most one reboot per
;;     --reboot-interval seconds, so a loop of requests cannot keep the
;;     machine rebooting.
;;   - Cap the battery's charge (T462): an empty file REQUESTS/charge-limit-N,
;;     N 80 or 100, from `system-hud cap` (segel's System HUD), writes N to
;;     the battery's charge_control_end_threshold and keeps it in
;;     /var/lib/root-helper/charge-limit, which each pass applies again when
;;     the knob drifts from it (the kernel starts at 100 after a boot).
;;
;; guile root-helper.scm [--once] [--root DIR] [--user NAME or --uid N] [--interval S]
;;                       [--heavy-max BYTES] [--heavy-swap-max BYTES]
;;                       [--reboot-command PROGRAM] [--reboot-interval S]
;; --root prefixes every path, for desktop/build/root-helper/test.bb.

(use-modules (ice-9 ftw)
             (ice-9 rdelim)
             (ice-9 regex)
             (ice-9 textual-ports)
             (srfi srfi-1)
             (srfi srfi-26))

(define (arg name default)
  (let ((tail (member name (command-line))))
    (if (and tail (pair? (cdr tail))) (cadr tail) default)))

(define root (arg "--root" ""))
(define (path . parts) (string-append root (string-join parts "")))
(define user-uid
  (let ((user (arg "--user" #f)))
    (if user (passwd:uid (getpwnam user)) (string->number (arg "--uid" "1000")))))
(define interval (string->number (arg "--interval" "2")))
(define heavy-max (arg "--heavy-max" (number->string (* 6 1024 1024 1024))))
(define heavy-swap-max (arg "--heavy-swap-max" (number->string (* 2 1024 1024 1024))))

(define requests (path "/run/root-helper/requests"))
(define cgroup (path "/sys/fs/cgroup"))
(define heavy (string-append cgroup "/heavy"))
(define out-log (path "/var/log/root-helper/system.log"))
(define out-dir (path "/run/root-helper/out"))
(define debugfs (path "/sys/kernel/debug"))
(define offsets-file (path "/var/lib/root-helper/offsets"))
(define reboot-dir (path "/var/lib/remote-reboot"))
(define autologin-token (string-append reboot-dir "/autologin"))
(define last-reboot (string-append reboot-dir "/last"))
(define reboot-command (arg "--reboot-command" "/run/current-system/profile/sbin/reboot"))
(define reboot-interval (string->number (arg "--reboot-interval" "600")))

(define (say . xs)
  (display (string-join (map (lambda (x) (if (string? x) x (object->string x))) xs) " "))
  (newline)
  (force-output))

(define (read-file f)
  (catch #t (lambda () (call-with-input-file f get-string-all)) (const #f)))

(define (write-file f s)
  (catch #t
    (lambda () (call-with-output-file f (cut display s <>)) #t)
    (lambda (key . args) (say "cannot write" f key) #f)))

(define (mkdir-p d)
  (unless (or (string-null? d) (file-exists? d))
    (mkdir-p (dirname d))
    (mkdir d)))

(define (owner f) (catch #t (lambda () (stat:uid (stat f))) (const #f)))

(define (pids)
  (filter-map string->number (or (scandir (path "/proc")) '())))

(define (proc f pid) (path "/proc/" (number->string pid) "/" f))

(define (nul-split s) (if s (string-split s #\nul) '()))

;;; Protection

(define protected-adj -500)

(define (protect? argv env)
  "Whether a process with ARGV and ENV, lists of strings, is the controller
or the Router: varv super serve, or the Router's varv acp and Claude Code."
  (let ((has (lambda (xs . seq)
               (let loop ((xs xs))
                 (cond ((< (length xs) (length seq)) #f)
                       ((equal? (list-head xs (length seq)) seq) #t)
                       (else (loop (cdr xs))))))))
    ;; desktop/bin/varv execs bb -m varv.main in the same pid, so either form.
    (or (and (has argv "super" "serve")
             (or (member "varv.main" argv) (any (cut string-suffix? "/varv" <>) argv)))
        (and (member "VARV_ROLE=router" env)
             (or (has argv "acp")
                 (any (cut string-contains <> "claude") (list-head argv (min 3 (length argv)))))))))

;; Pids already looked at, so a pass reads only new processes; emptied each
;; minute, which also covers a reused pid.
(define seen (make-hash-table))
(define passes 0)

(define (protect!)
  (set! passes (1+ passes))
  (when (zero? (modulo passes 30)) (hash-clear! seen))
  (for-each
   (lambda (pid)
     (when (and (not (hash-ref seen pid))
                (begin (hash-set! seen pid #t) #t)
                (eqv? user-uid (owner (proc "" pid))))
       (let ((argv (nul-split (read-file (proc "cmdline" pid))))
             (env (nul-split (read-file (proc "environ" pid))))
             (adj (string->number (string-trim-both (or (read-file (proc "oom_score_adj" pid)) "x")))))
         (when (and adj (> adj protected-adj) (protect? argv env))
           (when (write-file (proc "oom_score_adj" pid) (number->string protected-adj))
             (say "protected" pid (string-join (list-head argv (min 6 (length argv))) " ")))))))
   (pids)))

;;; The heavy cgroup

(define (enable-memory!)
  (mkdir-p heavy)
  (for-each (lambda (d)
              (let ((f (string-append d "/cgroup.subtree_control")))
                (unless (string-contains (or (read-file f) "") "memory")
                  (write-file f "+memory"))))
            (list cgroup heavy))
  (unless (equal? (string-trim-both (or (read-file (string-append heavy "/memory.max")) "")) heavy-max)
    (write-file (string-append heavy "/memory.max") heavy-max)
    (write-file (string-append heavy "/memory.swap.max") heavy-swap-max)))

(define (heavy! pid)
  (let ((leaf (string-append heavy "/job-" (number->string pid))))
    (mkdir-p leaf)
    ;; One job's OOM kills the whole job, not one of its processes.
    (write-file (string-append leaf "/memory.oom.group") "1")
    (when (write-file (string-append leaf "/cgroup.procs") (number->string pid))
      (say "heavy" pid))))

(define (sweep-leaves!)
  (for-each (lambda (name)
              (let* ((leaf (string-append heavy "/" name))
                     (events (read-file (string-append leaf "/cgroup.events"))))
                (when (and events (string-contains events "populated 0"))
                  (catch #t (lambda () (rmdir leaf)) (const #f)))))
            (or (scandir heavy (cut string-prefix? "job-" <>)) '())))

(define (dmabuf-snapshot!)
  "Copy debugfs's dma-buf list and each DRM device's atomic state into
OUT-DIR/dmabuf-snapshot.txt for the user.  OUT-DIR is root's, so the user
cannot plant a link there; the file is written beside it and renamed."
  (mkdir-p out-dir)
  (when (zero? (getuid)) (chown out-dir 0 -1))
  (chmod out-dir #o755)
  (let* ((dri (string-append debugfs "/dri"))
         (states (map (lambda (d) (string-append dri "/" d "/state"))
                      (or (scandir dri (lambda (n) (not (member n '("." ".."))))) '())))
         (sections (filter-map (lambda (f)
                                 (let ((s (read-file f)))
                                   (and s (string-append "==== " f "\n" s))))
                               (cons (string-append debugfs "/dma_buf/bufinfo") states)))
         (tmp (string-append out-dir "/.dmabuf-snapshot.tmp"))
         (dest (string-append out-dir "/dmabuf-snapshot.txt")))
    (catch #t (lambda () (delete-file tmp)) (const #f))
    (let ((port (open tmp (logior O_WRONLY O_CREAT O_EXCL) #o600)))
      (display (string-join sections "\n") port)
      (close-port port))
    (chown tmp user-uid -1)
    (rename-file tmp dest)
    (say "dmabuf snapshot" (length sections) "sections")))

;;; Charge limit

(define charge-limits '(80 100))
(define charge-limit-file (path "/var/lib/root-helper/charge-limit"))
(define power-supply (path "/sys/class/power_supply"))

(define (charge-knob)
  "The first battery's charge_control_end_threshold, or #f without one."
  (any (lambda (d)
         (let ((f (string-append power-supply "/" d "/charge_control_end_threshold")))
           (and (file-exists? f) f)))
       (or (scandir power-supply (lambda (n) (not (member n '("." ".."))))) '())))

(define (read-number f)
  (let ((s (read-file f))) (and s (string->number (string-trim-both s)))))

;; The limit the knob last refused, so a refusal is tried and logged once,
;; not every pass; a new request tries again.
(define charge-refused #f)

(define (apply-charge-limit!)
  "Write the kept limit to the knob when it differs (after a boot, or a
request just taken)."
  (let ((want (read-number charge-limit-file))
        (knob (charge-knob)))
    (when (and want knob (memv want charge-limits) (not (eqv? want charge-refused))
               (not (eqv? want (read-number knob))))
      (if (and (write-file knob (number->string want)) (eqv? want (read-number knob)))
          (log-line! (string-append "charge limit " (number->string want) " %"))
          (begin
            (set! charge-refused want)
            (log-line! (string-append "charge limit " (number->string want) " %: the knob refused it")))))))

(define (charge-limit! n)
  (if (memv n charge-limits)
      (begin
        (mkdir-p (dirname charge-limit-file))
        (write-file charge-limit-file (number->string n))
        (set! charge-refused #f)
        (apply-charge-limit!))
      (say "charge limit refused:" n)))

;;; Reboot

(define (log-line! s)
  "Say S and add it to OUT-LOG, which the user can read."
  (say s)
  (catch #t
    (lambda ()
      (mkdir-p (dirname out-log))
      (let ((port (open-file out-log "a")))
        (display (strftime "%Y-%m-%dT%H:%M:%S root-helper: " (localtime (current-time))) port)
        (display s port)
        (newline port)
        (close-port port))
      (chmod out-log #o644))
    (const #f)))

(define (write-private! f s)
  "Write S to F, the helper's own and mode 0600, through a new file renamed
over it, so nobody else's file or link is ever written through."
  (let ((tmp (string-append f ".tmp")))
    (catch #t (lambda () (delete-file tmp)) (const #f))
    (let ((port (open tmp (logior O_WRONLY O_CREAT O_EXCL) #o600)))
      (display s port)
      (close-port port))
    (rename-file tmp f)))

(define (reboot!)
  (let* ((now (current-time))
         (last (string->number (string-trim-both (or (read-file last-reboot) "")))))
    (if (and last (<= 0 (- now last)) (< (- now last) reboot-interval))
        (log-line! (string-append "reboot refused: the last was " (number->string (- now last))
                                  " s ago, under " (number->string reboot-interval) " s"))
        (begin
          (mkdir-p reboot-dir)
          (chmod reboot-dir #o700)
          (write-private! last-reboot (number->string now))
          (write-private! autologin-token
                          (string-append (number->string now) " "
                                         (string-trim-both (or (read-file (path "/proc/sys/kernel/random/boot_id")) ""))
                                         "\n"))
          (log-line! "reboot requested: auto-login armed, rebooting")
          (sync)
          (let ((status (status:exit-val (system* reboot-command))))
            ;; Rebooting stops this service, so returning means it failed.
            (unless (eqv? 0 status)
              (catch #t (lambda () (delete-file autologin-token)) (const #f))
              (log-line! (string-append "reboot failed (" (object->string status) "); auto-login disarmed"))))))))

(define (serve-requests!)
  (mkdir-p requests)
  (unless (eqv? user-uid (owner requests))
    (chown requests user-uid -1)
    (chmod requests #o700))
  (for-each
   (lambda (name)
     (let* ((f (string-append requests "/" name))
            (m (string-match "^heavy-([0-9]+)$" name))
            (pid (and m (string->number (match:substring m 1)))))
       ;; Only the user's own request for the user's own process.
       (when (and pid (eqv? user-uid (owner f)) (eqv? user-uid (owner (proc "" pid))))
         (catch #t (lambda () (enable-memory!) (heavy! pid))
           (lambda (key . args) (say "heavy" pid "failed:" key args))))
       (when (and (string=? name "reboot") (eqv? user-uid (owner f)))
         (catch #t (lambda () (delete-file f)) (const #f))
         (catch #t reboot!
           (lambda (key . args) (say "reboot failed:" key args))))
       (let ((m (string-match "^charge-limit-([0-9]+)$" name)))
         (when (and m (eqv? user-uid (owner f)))
           (catch #t (lambda () (charge-limit! (string->number (match:substring m 1))))
             (lambda (key . args) (say "charge limit failed:" key args)))))
       (when (and (string=? name "dmabuf-snapshot") (eqv? user-uid (owner f)))
         (catch #t dmabuf-snapshot!
           (lambda (key . args) (say "dmabuf snapshot failed:" key args))))
       (catch #t (lambda () (delete-file f)) (const #f))))
   (or (scandir requests (lambda (n) (not (member n '("." ".."))))) '())))

;;; System log lines

(define sources
  ;; file, and the lines worth copying
  `(("/var/log/messages" . "offload|guix-builder|build machine|dns|resolv|name resolution|nameserver|tailscale|networkmanager.*(state|connect)")
    ("/var/log/guix-daemon.log" . "offload|build machine|guix-builder|substitut.*(fail|error|unreachable)|cannot|error")
    ("/var/log/tailscaled.log" . "dns|magicdns|health|unreachable|derp.*(fail|error)|link change|timeout")
    ("/var/log/earlyoom.log" . "low memory|sending sig|escalat|exited|kill failed|error")))

(define (read-offsets)
  (let ((s (read-file offsets-file)))
    (or (and s (catch #t (lambda () (with-input-from-string s read)) (const #f))) '())))

(define (copy-logs!)
  (let ((offsets (read-offsets)) (lines '()))
    (define new-offsets
      (map (lambda (src)
             (let* ((f (path (car src)))
                    (re (make-regexp (cdr src) regexp/icase regexp/extended))
                    (size (catch #t (lambda () (stat:size (stat f))) (const #f)))
                    (from (or (assoc-ref offsets (car src))
                              ;; First sight: the last 256 kB.
                              (and size (max 0 (- size 262144))))))
               (cond
                ((not size) (cons (car src) 0))
                (else
                 (let ((from (if (< size from) 0 from)))  ; rotated
                   (call-with-input-file f
                     (lambda (port)
                       ;; One byte, one character, so positions are byte offsets.
                       (set-port-encoding! port "ISO-8859-1")
                       (seek port from SEEK_SET)
                       (let loop ((pos from))
                         (let ((line (read-line port 'concat)))
                           (if (or (eof-object? line) (not (string-suffix? "\n" line)))
                               (cons (car src) pos)
                               (begin
                                 (when (regexp-exec re line)
                                   (set! lines (cons (string-append (basename (car src)) ": " line) lines)))
                                 (loop (+ pos (string-length line))))))))))))))
           sources))
    (unless (null? lines)
      (mkdir-p (dirname out-log))
      (when (> (catch #t (lambda () (stat:size (stat out-log))) (const 0)) (* 5 1024 1024))
        (rename-file out-log (string-append out-log ".1")))
      (let ((port (open-file out-log "a")))
        (set-port-encoding! port "ISO-8859-1")
        (for-each (lambda (l)
                    (display (strftime "%Y-%m-%dT%H:%M:%S " (localtime (current-time)))  port)
                    (display l port))
                  (reverse lines))
        (close-port port))
      (chmod out-log #o644))
    (mkdir-p (dirname offsets-file))
    (write-file offsets-file (object->string new-offsets))))

;;; Main

(define (step!)
  (for-each (lambda (thunk)
              (catch #t thunk (lambda (key . args) (say "step failed:" key args))))
            (list protect! serve-requests! apply-charge-limit! sweep-leaves! copy-logs!)))

(if (member "--once" (command-line))
    (step!)
    (begin
      (say "root helper for uid" user-uid "every" interval "s")
      (let loop ()
        (step!)
        (sleep interval)
        (loop))))
