(define-module (engstrand features perf)
  #:use-module (engstrand features packages)
  #:use-module (gnu packages linux)
  #:use-module (gnu services)
  #:use-module (gnu services base)
  #:use-module (gnu services shepherd)
  #:use-module (gnu services sysctl)
  #:use-module (gnu system pam)
  #:use-module (guix gexp)
  #:export (feature-familiar-perf))

;; VM, writeback, compaction, and resource-limit tuning tailored to 16 GB RAM
;; with 16 KiB ARM64 pages and zstd zram.
(define %vm-perf-sysctl
  (simple-service 'familiar-vm-perf-sysctl sysctl-service-type
                  '(("vm.vfs_cache_pressure" . "50")
                    ("vm.compaction_proactiveness" . "0")
                    ("vm.dirty_ratio" . "10")
                    ("vm.dirty_background_ratio" . "3")
                    ("vm.max_map_count" . "1048576")
                    ("fs.inotify.max_user_instances" . "1024")
                    ("fs.file-max" . "2097152")
                    ("kernel.kptr_restrict" . "2"))))

;; Raise hard RLIMIT_NOFILE so modern runtimes (Bazel/JVM, Bun, Rust, Chrome)
;; can bump their soft limit while keeping soft 1024 for select() safety.
(define %nofile-pam-limits
  (service pam-limits-service-type
           (list (pam-limits-entry "*" 'soft 'nofile 1024)
                 (pam-limits-entry "*" 'hard 'nofile 1048576)
                 (pam-limits-entry "root" 'soft 'nofile 1024)
                 (pam-limits-entry "root" 'hard 'nofile 1048576))))

;; Cap dirty writeback buffering on slow/removable disks so copies do not stall
;; sync/umount/suspend. Keep the USB rule last so it overrides removable/HDD.
(define %writeback-limits-service
  (udev-rules-service 'writeback-limits
                      (udev-rule "61-writeback-limits.rules"
                                 (string-append
                                  "ACTION==\"add|change\", SUBSYSTEM==\"block\", ENV{DEVTYPE}==\"disk\", ATTR{removable}==\"1\", "
                                  "ATTR{bdi/strict_limit}=\"1\", ATTR{bdi/max_bytes}=\"268435456\"\n"
                                  "ACTION==\"add|change\", SUBSYSTEM==\"block\", ENV{DEVTYPE}==\"disk\", KERNEL==\"sd[a-z]*\", "
                                  "ATTR{queue/rotational}==\"1\", ATTR{bdi/strict_limit}=\"1\", ATTR{bdi/max_bytes}=\"268435456\"\n"
                                  "ACTION==\"add|change\", SUBSYSTEM==\"block\", ENV{DEVTYPE}==\"disk\", KERNEL==\"mmcblk[0-9]*\", "
                                  "ATTR{bdi/strict_limit}=\"1\", ATTR{bdi/max_bytes}=\"268435456\"\n"
                                  "ACTION==\"add|change\", SUBSYSTEM==\"block\", ENV{DEVTYPE}==\"disk\", ENV{ID_BUS}==\"usb\", "
                                  "ATTR{bdi/strict_limit}=\"1\", ATTR{bdi/max_bytes}=\"16777216\"\n"))))

;; On 16 KiB ARM64 pages, PMD hugepages are 32 MiB (order-11, high compaction
;; failure rate), whereas hardware CONT_PTE coalesces 128 x 16 KiB = 2 MiB.
;; Disable 32 MiB PMD THP and opt into 2 MiB / 128 KiB / 64 KiB mTHP on madvise.
(define %mthp-activation
  (simple-service 'familiar-mthp activation-service-type
    #~(for-each
       (lambda (entry)
         (let ((p (string-append "/sys/kernel/mm/transparent_hugepage/hugepages-"
                                 (car entry) "/enabled")))
           (when (file-exists? p)
             (call-with-output-file p
               (lambda (port) (display (cdr entry) port))))))
       '(("32768kB" . "never\n")
         ("2048kB"  . "madvise\n")
         ("128kB"   . "madvise\n")
         ("64kB"    . "madvise\n")))))

;; Builder network tuning: BBR requires fq pacing (without it, bursty Tailscale
;; UDP sends hit heavy retransmits), and Tailscale magicsock requests 7 MiB UDP
;; buffers that get clamped at Linux's 4 MiB default.
(define %builder-net-sysctl
  (simple-service 'familiar-builder-net-sysctl sysctl-service-type
                  '(("net.core.default_qdisc" . "fq")
                    ("net.ipv4.tcp_congestion_control" . "bbr")
                    ("net.core.rmem_max" . "16777216")
                    ("net.core.wmem_max" . "16777216")
                    ("net.ipv4.tcp_wmem" . "16384 131072 16777216")
                    ("net.ipv4.tcp_slow_start_after_idle" . "0")
                    ("net.ipv4.tcp_mtu_probing" . "1")
                    ("net.core.netdev_max_backlog" . "4096"))))

;; sysctl default_qdisc only affects interfaces initialized after it runs; apply
;; fq to eth0 explicitly so both boot and live `guix deploy` enable pacing.
(define %builder-eth0-fq-service
  (simple-service 'familiar-builder-eth0-fq shepherd-root-service-type
    (list (shepherd-service
           (provision '(builder-eth0-fq))
           (requirement '(networking sysctl))
           (one-shot? #t)
           (documentation "Attach fq qdisc to eth0 for BBR packet pacing.")
           (start #~(lambda _
                      (or (not (file-exists? "/sys/class/net/eth0"))
                          (zero? (system* #$(file-append iproute "/sbin/tc")
                                          "qdisc" "replace" "dev" "eth0" "root" "fq")))))))))

(define (feature-familiar-perf)
  (feature-package-set
   'familiar-perf
   #:system-services (list %vm-perf-sysctl
                           %nofile-pam-limits
                           %writeback-limits-service
                           %mthp-activation)
   #:builder-services (list %builder-net-sysctl
                            %builder-eth0-fq-service)))
