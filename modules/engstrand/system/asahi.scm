(define-module (engstrand system asahi)
  #:use-module (engstrand asahi beatdrop)
  #:use-module (engstrand asahi kernel)
  #:use-module (engstrand asahi services)
  #:use-module (engstrand asahi touchid)
  #:use-module ((engstrand asahi sound) #:prefix asahi:)
  #:use-module (engstrand packages flatpak)
  #:use-module (engstrand packages j313-sched)
  #:use-module (engstrand packages root-helper)
  #:use-module (engstrand system bazel-sandbox)
  #:use-module (engstrand system bootloader)
  #:use-module (engstrand system firewall)
  #:use-module (engstrand system builder-keys)
  #:use-module (engstrand system greeter)
  #:use-module (engstrand topology)
  #:use-module (gnu)
  #:use-module (gnu packages base)
  #:use-module (gnu packages bash)
  #:use-module (gnu packages dns)
  #:use-module (gnu packages gnome)
  #:use-module (gnu packages linux)
  #:use-module (gnu packages ncurses)
  #:use-module (gnu packages package-management)
  #:use-module (gnu packages ssh)
  #:use-module (gnu services base)
  #:use-module (gnu services dbus)
  #:use-module (gnu services desktop)
  #:use-module (gnu services linux)
  #:use-module (gnu services mcron)
  #:use-module (gnu services networking)
  #:use-module (gnu services sound)
  #:use-module (gnu services ssh)
  #:use-module (gnu services shepherd)
  #:use-module (gnu services sysctl)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module (srfi srfi-1)
  #:export (make-base-os))

(define %offload-key-activation
  (simple-service 'familiar-offload-key activation-service-type
    (with-imported-modules '((guix build utils))
      #~(begin
         (use-modules (guix build utils))
         (let ((key "/etc/guix/offload/id_ed25519"))
           (unless (file-exists? key)
             (mkdir-p "/etc/guix/offload")
             (chmod "/etc/guix/offload" #o755)
             (system* #$(file-append openssh "/bin/ssh-keygen")
                      "-q" "-t" "ed25519" "-N" "" "-C" "asahi-guix offload"
                      "-f" key)
             (chmod key #o600)
             (chmod (string-append key ".pub") #o644)))))))

;; Bypass captive/corporate resolvers that sinkhole tailscale.{com,io}.
(define %tailscale-control-dns
  (plain-file "tailscale-control.conf"
              (string-append
               "server=/tailscale.com/1.1.1.1\n"
               "server=/tailscale.com/9.9.9.9\n"
               "server=/tailscale.io/1.1.1.1\n"
               "server=/tailscale.io/9.9.9.9\n")))

;; Raise NetworkManager's dnsmasq cache from its 400-entry default.
(define %dnsmasq-cache
  (plain-file "cache-size.conf" "cache-size=4096\n"))

;; Disable Wi-Fi power saving (brcmfmac) to avoid latency spikes and throughput caps.
(define %wifi-powersave-off
  (plain-file "wifi-powersave-off.conf"
              "[connection]\nwifi.powersave=2\n"))

(define %global-dns-polkit
  (file-union
   "polkit-nm-global-dns"
   `(("share/polkit-1/rules.d/50-nm-global-dns.rules"
      ,(plain-file
        "50-nm-global-dns.rules"
        "polkit.addRule(function(action, subject) {
    if (action.id == \"org.freedesktop.NetworkManager.settings.modify.global-dns\" &&
        subject.user == \"engstrand\") {
        return polkit.Result.YES;
    }
});
")))))

(define %builder-signing-key (builder-key-file "builder-signing.pub"))
(define %builder-host-key (builder-key-string "host-key.pub"))
(define %builder? (and %builder-signing-key %builder-host-key #t))
(define %r2-substitute-url (r2-substitute-url))

(define %builder-machines
  (if %builder?
      (list #~(build-machine
               (name #$%builder-host)
               (systems '("aarch64-linux"))
               (port #$%builder-ssh-port)
               (user "offload")
               (host-key #$%builder-host-key)
               (private-key "/etc/guix/offload/id_ed25519")
               (parallel-builds 2)
               ;; Ignore the load average: it counts the queued threads of CI and ssh
               ;; jobs, which leave two CPUs free (%background-prefix in builder.scm).
               (overload-threshold #f)))
      '()))

(define %local-max-jobs (if %builder? "0" "2"))

(define %earlyoom-kills-log "/var/log/earlyoom-kills.log")

(define %earlyoom-kill-hook
  (computed-file "earlyoom-kill-hook"
    #~(begin
        (call-with-output-file #$output
          (lambda (port)
            (format port "#!~a
umask 022
name=${EARLYOOM_NAME//[^[:graph:]]/_}
printf '%(%Y-%m-%dT%H:%M:%S%z)T pid=%s uid=%s name=%s\\n' -1 \"${EARLYOOM_PID}\" \"${EARLYOOM_UID}\" \"$name\" >> ~a
"
                    #$(file-append bash-minimal "/bin/bash")
                    #$%earlyoom-kills-log)))
        (chmod #$output #o555))))

(define %earlyoom-kills-log-activation
  (simple-service 'familiar-earlyoom-kills-log activation-service-type
    #~(let ((log #$%earlyoom-kills-log))
        (close-port (open-file log "a"))
        (chmod log #o644))))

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

;; A test that aborts segel empties the core it made, since it cannot delete it.
;; The hour spares one the handler has just opened.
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

(define %store-gc-jobs
  (list #~(job "23 * * * *" "guix gc --free-space=25G")
        #~(job "40 12 * * *" #$%core-prune)))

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

(define %root-helper-service
  (simple-service 'familiar-root-helper shepherd-root-service-type
    (list (shepherd-service
           (provision '(root-helper))
           (requirement '(user-processes))
           (documentation "Protect varv's controller and Router from earlyoom, cap heavy jobs' memory, and copy offload, DNS and earlyoom log lines for the user.")
           (start #~(make-forkexec-constructor
                     (list #$(file-append root-helper "/bin/root-helper")
                           "--user" "engstrand"
                           #$@(if (biogate?)
                                  '("--biogate-pubkey" "/run/biogate/pubkey")
                                  '()))
                     #:log-file "/var/log/root-helper.log"))
           (stop #~(make-kill-destructor))
           (respawn? #t)))))

(define %j313-schedd-service
  (simple-service 'familiar-j313-schedd shepherd-root-service-type
    (list (shepherd-service
           (provision '(j313-schedd))
           (requirement '(file-systems user-processes))
           (documentation "Load and supervise the J313 M1 sched_ext BPF scheduler.")
           ;; Stop respawning after 3 exits in 60 s and leave the kernel on EEVDF.
           (respawn? #t)
           (respawn-delay 10)
           (respawn-limit #~'(3 . 60))
           (start #~(make-forkexec-constructor
                     (list #$(file-append j313-sched "/bin/j313-schedd")
                           "--pin-dir" "/sys/fs/bpf/j313_sched"
                           "--user-uid" "1000")
                     #:log-file "/var/log/j313-schedd.log"))
           (stop #~(make-kill-destructor))))))

;; Guix's elogind-configuration lacks a linger field (PR 12720); create linger file directly.
(define %elogind-linger-activation
  (simple-service 'familiar-elogind-linger activation-service-type
    #~(let ((dir "/var/lib/elogind/linger"))
        (for-each (lambda (d) (unless (file-exists? d) (mkdir d #o755)))
                  (list "/var/lib/elogind" dir))
        (close-port (open-file (string-append dir "/engstrand") "a")))))

;; Pass vkms options via /proc/cmdline: Guix's modprobe ignores /etc/modprobe.d.
(define %vkms-kernel-arguments
  '("vkms.enable_overlay=1" "vkms.enable_cursor=0" "vkms.enable_writeback=0"))

;; 1 skips the queue registers of channels a job leaves unused; 2 is an audit
;; mode that reads them back instead.
(define %ane-kernel-arguments '("ane.tq_bar_cache=1"))

;; Let iwd own roaming decisions instead of brcmfmac's internal firmware roamer.
(define %brcmfmac-kernel-arguments '("brcmfmac.roamoff=1"))

;; Spread wlan0 RX softirqs across the four M1 P-cores (CPUs 4-7, mask 0xf0)
;; instead of trapping them on E-core CPU 0 alongside brcmf_pcie_intr.
(define %wlan-rps-service
  (udev-rules-service 'wlan-rps
                      (udev-rule "70-wlan-rps.rules"
                                 (string-append
                                  "ACTION==\"add\", SUBSYSTEM==\"net\", KERNEL==\"wlan0\", "
                                  "ATTR{queues/rx-0/rps_cpus}=\"f0\"\n"))))

;; Move vkms off seat0 before elogind's 73-seat-late.rules so live wlroots ignores it.
(define %vkms-seat-service
  (udev-rules-service 'vkms-seat
                      (udev-rule "72-vkms-seat.rules"
                                 (string-append
                                  "SUBSYSTEM==\"drm\", KERNEL==\"card[0-9]*\", KERNELS==\"vkms\", "
                                  "ENV{ID_SEAT}=\"seat-vkms\", TAG-=\"seat\", TAG-=\"master-of-seat\", TAG-=\"uaccess\"\n"))))

(define %unused-base-packages
  '("nano" "mg" "nvi" "info-reader" "wireless-tools" "dhcpcd" "lzip"))

(define* (make-base-os #:key root-uuid esp-uuid channels)
  (unless (and (string? root-uuid) (string? esp-uuid) (pair? channels))
    (error "Supply root/ESP UUIDs and pinned channels"))
  (let ((active-kernel (if (touchid-kernel?) linux-asahi-touchid linux-asahi)))
    (operating-system
      (kernel active-kernel)
      (kernel-loadable-modules
       (append (list linux-asahi-ane
                     (make-vkms-module active-kernel)
                     (make-avd-module active-kernel))
               (if (beatdrop?) (list (make-macaudio-module active-kernel)) '())))
     (kernel-arguments (cons* "net.ifnames=0"
                              (append %vkms-kernel-arguments
                                      %ane-kernel-arguments
                                      %brcmfmac-kernel-arguments
                                      (if (touchid-kernel?) %touchid-os-uuid-args '())
                                      %default-kernel-arguments)))
     (host-name %laptop-host)
     (timezone "Europe/London")
     (locale "en_US.utf8")
     (keyboard-layout (keyboard-layout "us"))
     (bootloader %familiar-bootloader-config)
     (initrd-modules (cons* "uas" %asahi-initrd-modules))
     (users
      (cons* (user-account
              (name "root")
              (group "root")
              (uid 0)
              (home-directory "/root")
              (password #f))
             %base-user-accounts))
     (file-systems
      (cons* (file-system
               (device (uuid root-uuid))
               (mount-point "/")
               (needed-for-boot? #t)
               (type "btrfs")
               ;; Early boot passes options verbatim to mount(2), so atime
               ;; must be a flag; btrfs rejects "noatime" as EINVAL.
               (flags '(no-atime))
               (options "compress=zstd:1"))
             (file-system
               (device (uuid esp-uuid 'fat))
               (mount-point "/boot/efi")
               (needed-for-boot? #t)
               (type "vfat")
               (options "umask=0077"))
             (file-system
               (device "bpffs")
               (mount-point "/sys/fs/bpf")
               (type "bpf")
               (flags '(no-suid no-dev no-exec))
               (check? #f))
             %base-file-systems))
     (packages
      (cons* flatpak/stable-exports ncurses j313-sched
             brightnessctl alsa-utils network-manager
             (list isc-bind "utils") ; dig
             (remove (lambda (p)
                       (member (package-name p) %unused-base-packages))
                     %base-packages)))
     (services
      (append
       (list %udev-backlight-service
             %offload-key-activation
             %earlyoom-kills-log-activation
             %core-pattern-activation
             (simple-service 'familiar-store-gc mcron-service-type %store-gc-jobs)
             %root-helper-service
             %j313-schedd-service
             %firewall-service
             %ptrace-hardening-sysctl
             %mesa-calibration-activation
             %elogind-linger-activation
             %vkms-seat-service
             %wlan-rps-service
             %bazel-sandbox-service
             (udev-rules-service 'ane-accel
                                 (udev-rule "70-ane-accel.rules"
                                            "SUBSYSTEM==\"accel\", GROUP=\"video\", MODE=\"0660\"\n"))
             %segel-greeter-service
             (service kernel-module-loader-service-type '("asahi" "appledrm"))
             (service zram-device-service-type
                      (zram-device-configuration
                       (size "8G")
                       (compression-algorithm 'zstd)
                       (priority 100)))
             (simple-service 'familiar-zram-sysctl sysctl-service-type
                             '(("vm.swappiness" . "100")
                               ("vm.page-cluster" . "0")))
             (simple-service 'familiar-net-sysctl sysctl-service-type
                             '(("net.ipv4.tcp_slow_start_after_idle" . "0")
                               ("net.ipv4.tcp_mtu_probing" . "1")
                               ("net.core.rmem_max" . "16777216")
                               ("net.core.wmem_max" . "16777216")
                               ("net.ipv4.tcp_wmem" . "16384 131072 16777216")
                               ("net.core.netdev_max_backlog" . "4096")))
             (service earlyoom-service-type
                      (earlyoom-configuration
                       (minimum-available-memory 10)
                       (minimum-free-swap 40)
                       (prefer-regexp
                        "^(java|chromium|headless_shell)$")
                       (avoid-regexp
                        "^(segel|sway|Xwayland|greetd|roder|kaj|shepherd|pipewire.*|wireplumber|beatdropd.*|elogind|dbus-daemon|guix-daemon)$")
                       (memory-report-interval 60)
                       (send-notification-command %earlyoom-kill-hook)))
             (service btrfs-scrub-service-type
                      (btrfs-scrub-configuration
                       (schedule "0 12 * * *")))
             (service asahi:alsa-service-type
                      (asahi:alsa-configuration
                       (alsa-ucm-conf (if (beatdrop?)
                                          asahi-alsa-ucm-conf/beatdrop
                                          asahi:asahi-alsa-ucm-conf))))
             (if (beatdrop?)
                 (service beatdropd-service-type)
                 (service speakersafetyd-service-type))
             (service rtkit-service-type)
             (service elogind-service-type
                      (elogind-configuration
                       (handle-power-key 'suspend)))
             (service dbus-root-service-type)
             (service polkit-service-type)
             polkit-wheel-service
             (simple-service 'polkit-nm-global-dns polkit-service-type
                             (list %global-dns-polkit))
             (service udisks-service-type)
             (service upower-service-type)
             (service ntp-service-type)
             (service x11-socket-directory-service-type))
       (if (biogate?)
           (list (service biogate-service-type)
                 (service cap-execd-service-type)
                 (service bio-ssh-agent-service-type))
           '())
       (if (touchid-kernel?)
           (list (service apple-sep-loader-service-type))
           '())
       (modify-services (cons* %udev-mtd-by-name-service
                               (service asahi-firmware-service-type)
                               (service iwd-service-type
                                        (iwd-configuration
                                         (config
                                          (iwd-settings
                                           (general
                                            (iwd-general-settings
                                             (extra-options
                                              '(("RoamThreshold5G" . "-65")
                                                ("RoamThreshold" . "-60")
                                                ("RoamRetryInterval" . "30")))))
                                           (extra-config
                                            '("[Rank]"
                                              "BandModifier5GHz=2.0"
                                              "BandModifier2_4GHz=0.5"
                                              ""
                                              "[DriverQuirks]"
                                              "PowerSaveDisable=brcmfmac"))))))
                               (service network-manager-service-type
                                        (network-manager-configuration
                                         (shepherd-requirement '(iwd))
                                         (dns "dnsmasq")
                                         (extra-configuration-files
                                          `(("wifi-powersave-off.conf" ,%wifi-powersave-off)))
                                         (dnsmasq-configuration-files
                                          `(("tailscale-control.conf" ,%tailscale-control-dns)
                                            ("cache-size.conf" ,%dnsmasq-cache)))))
                               %base-services)
         (console-font-service-type config => (console-font-terminus config))
         (guix-service-type
          config => (guix-configuration
                      (inherit config)
                      (channels channels)
                      (authorized-keys (append (if %builder? (list %builder-signing-key) '())
                                               (guix-configuration-authorized-keys config)))
                      (substitute-urls (append (if %r2-substitute-url (list %r2-substitute-url) '())
                                               (if %builder? (list %builder-publish-url) '())
                                               %upstream-substitute-urls))
                      (build-machines (append %builder-machines
                                              (guix-configuration-build-machines config)))
                      (extra-options (list (string-append "--max-jobs=" %local-max-jobs)
                                           "--cores=4"))))))))))
