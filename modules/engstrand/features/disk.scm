(define-module (engstrand features disk)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu packages base)
  #:use-module (gnu packages bash)
  #:use-module (gnu packages linux)
  #:use-module (gnu packages package-management)
  #:use-module (gnu services)
  #:use-module (gnu services base)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:export (feature-familiar-disk))

;; Kernel ignores RLIMIT_CORE when piping core_pattern, so check %c in the handler.
(define %core-dir "/var/lib/cores")

(define %core-handler
  (computed-file "core-handler"
    #~(begin
        (call-with-output-file #$output
          (lambda (port)
            (format port "#!~a
# core-handler PID UID SOFT-LIMIT TIME COMM, from kernel.core_pattern
PATH=~a/bin
[ \"$3\" = 0 ] && exit 0
dir=~a
mkdir -p \"$dir\" && chmod 755 \"$dir\"
n=0
for old in $(ls -1t \"$dir\"/core.* 2>/dev/null); do
  [ -s \"$old\" ] || continue
  n=$((n + 1)); [ \"$n\" -ge 5 ] && rm -f -- \"$old\"
done
avail=$(df --output=avail -B1 \"$dir\" | tail -n 1)
if [ \"$avail\" -lt 20000000000 ]; then
  log=\"$dir\"/dropped.log
  echo \"$(date -Is) dropped core of pid $1 ($5): $avail bytes free\" >> \"$log\"
  tail -n 100 \"$log\" > \"$log.new\" && mv \"$log.new\" \"$log\"
  exit 0
fi
f=\"$dir/core.${5//[^[:alnum:]._-]/_}.$1.$4\"
umask 077
dd of=\"$f\" bs=1M count=8192 iflag=fullblock conv=sparse status=none
chown \"$2\" \"$f\"
"
                    #$(file-append bash-minimal "/bin/bash")
                    #$coreutils
                    #$%core-dir)))
        (chmod #$output #o555))))

(define %core-prune
  (computed-file "core-prune"
    #~(begin
        (call-with-output-file #$output
          (lambda (port)
            (format port "#!~a
exec ~a ~a -maxdepth 1 -type f -name 'core.*' \\( -mmin +10080 -o -empty -mmin +60 \\) -delete
"
                    #$(file-append bash-minimal "/bin/bash")
                    #$(file-append findutils "/bin/find")
                    #$%core-dir)))
        (chmod #$output #o555))))

(define (root-timer-service name cron command documentation max-duration)
  (shepherd-service
   (provision (list name))
   (requirement '(file-systems))
   (documentation documentation)
   (modules (cons* '(shepherd service timer) %default-modules))
   (start #~(make-timer-constructor
             (cron-string->calendar-event #$cron)
             (command (list #$@command))
             #:log-file #$(string-append "/var/log/" (symbol->string name) ".log")
             #:max-duration #$max-duration
             #:wait-for-termination? #t))
   (stop #~(make-timer-destructor))
   (actions (list shepherd-trigger-action))))

(define %disk-root-timers
  (simple-service 'familiar-disk-timers shepherd-root-service-type
    (list (root-timer-service
           'guix-store-gc
           "23 * * * *"
           (list (file-append guix "/bin/guix") "gc" "--free-space=25G")
           "Periodically reclaim GNU store space up to 25 GiB free."
           1800)
          (root-timer-service
           'core-prune
           "40 12 * * *"
           (list %core-prune)
           "Delete old or empty core dumps from /var/lib/cores."
           300)
          (root-timer-service
           'btrfs-scrub
           "0 12 * * *"
           (list (file-append btrfs-progs "/bin/btrfs") "scrub" "start" "-B" "/")
           "Run daily Btrfs scrub on the root filesystem."
           7200))))

(define %core-pattern-activation
  (simple-service 'familiar-core-pattern activation-service-type
    (with-imported-modules '((guix build utils))
      #~(begin
          (use-modules (guix build utils))
          (mkdir-p #$%core-dir)
          (chmod #$%core-dir #o755)
          (call-with-output-file "/proc/sys/kernel/core_pattern"
            (lambda (port)
              (display (string-append "|" #$%core-handler " %P %u %c %t %e") port)))))))

(define %disk-prune-service
  (simple-service 'familiar-disk-prune home-shepherd-service-type
    (list (home-timer-service
           'disk-prune
           "41 12 * * *"
           '("~/.local/bin/disk-prune")
           "Free Zig caches, idle caches and checkouts, and old Home and Guix generations."
           #:max-duration 1800))))

;; Use the lockless "none" scheduler on Apple NVMe SSDs instead of mq-deadline.
(define %nvme-scheduler-service
  (udev-rules-service 'nvme-scheduler
                      (udev-rule "71-nvme-scheduler.rules"
                                 (string-append
                                  "ACTION==\"add|change\", KERNEL==\"nvme[0-9]*n[0-9]*\", "
                                  "ATTR{queue/scheduler}=\"none\"\n"))))

;; Enable MGLRU with every component the CPU supports ("y"). The M1 lacks
;; hardware access-flag updates (no HAFDBS), so the kernel masks the page-table
;; walk and non-leaf PMD bits and reads back 0x0001; writing 7 gains nothing.
;; Also protect the active working set for 100 ms against thrashing under pressure.
(define %mglru-activation
  (simple-service 'familiar-mglru activation-service-type
    #~(begin
        (let ((p "/sys/kernel/mm/lru_gen/enabled"))
          (when (file-exists? p)
            (call-with-output-file p (lambda (port) (display "y\n" port)))))
        (let ((p "/sys/kernel/mm/lru_gen/min_ttl_ms"))
          (when (file-exists? p)
            (call-with-output-file p (lambda (port) (display "100\n" port))))))))

(define (feature-familiar-disk)
  (feature-package-set
   'familiar-disk
   #:system-services (list %core-pattern-activation
                           %nvme-scheduler-service
                           %mglru-activation
                           %disk-root-timers)
   #:home-services (list %disk-prune-service)))
