(define-module (engstrand system asahi)
  #:use-module (engstrand asahi beatdrop)
  #:use-module (engstrand asahi kernel)
  #:use-module (engstrand asahi services)
  #:use-module ((engstrand asahi sound) #:prefix asahi:)
  #:use-module (engstrand packages flatpak)
  #:use-module (engstrand packages root-helper)
  #:use-module (engstrand system bootloader)
  #:use-module (engstrand system firewall)
  #:use-module (engstrand system builder-keys)
  #:use-module (engstrand system greeter)
  #:use-module (gnu)
  #:use-module (gnu packages base)
  #:use-module (gnu packages bash)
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

;; T309: some networks' resolvers (IBMGuest's OpenDNS) sinkhole tailscale.com,
;; so tailscaled cannot reach its control server, logs out, and MagicDNS names
;; such as the offload builder stop resolving.  The dns-fallback Home service
;; pins all DNS to Cloudflare while Cloudflare answers.  When it is held on the
;; network's resolver, or not running, NetworkManager's dnsmasq still sends
;; Tailscale's own domains to public resolvers.
(define %tailscale-control-dns
  (plain-file "tailscale-control.conf"
              (string-append
               "server=/tailscale.com/1.1.1.1\n"
               "server=/tailscale.com/9.9.9.9\n"
               "server=/tailscale.io/1.1.1.1\n"
               "server=/tailscale.io/9.9.9.9\n")))

;; Lets dns-fallback, running as the user, set NetworkManager's global DNS
;; without a password prompt.  It grants only that action.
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

(define %builder-machines
  (if %builder?
      (list #~(build-machine
               (name #$%builder-host)
               (systems '("aarch64-linux"))
               (port #$%builder-ssh-port)
               (user "offload")
               (host-key #$%builder-host-key)
               (private-key "/etc/guix/offload/id_ed25519")
               ;; guix-builder's --max-jobs (system/builder.scm), so a
               ;; Worker's build no longer queues the person's switch.
               (parallel-builds 2)
               (overload-threshold 0.8)))
      '()))

;; Offload to guix-builder when configured; allow local builds otherwise.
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

;; Disk headroom (T458).  Hourly, like guix-builder's job (system/builder.scm)
;; but at 25G: guix gc does nothing while 25G is free, and otherwise deletes
;; dead store items until it is.  It frees what old generations no longer hold:
;; disk-prune (features/disk.scm) drops Home and Guix generations older than
;; a week but the newest ten, and make gc the system's, since that rewrites the
;; boot menu.  obs alert warns below 15G or 15% free.
(define %store-gc-jobs
  (list #~(job "23 * * * *" "guix gc --free-space=25G")))

;; Core dumps go through this handler, never to the crashing program's working
;; directory (T458: a 6.9G vela core sat in ~/guix).  The kernel pipes every
;; dump here whatever the core limit, so it honors the soft limit itself (%c;
;; 0 by default, raised only in segel's session by segel-session.scm), keeps
;; the newest five in /var/lib/cores, writes nothing while / has under 20G
;; free, and stops at 8G, sparse, owned by the crashing user.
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

;; Root work for the desktop, from the store (T322): oom_score_adj -500 for
;; the varv super controller and Router, the heavy-job slot's memory cap
;; (requests under /run/root-helper/requests from varv.heavy), and a copy of the
;; offload, DNS and earlyoom lines of root-only logs in
;; /var/log/root-helper/system.log, which obs logs reads; also the remote
;; reboot (T444) and the battery's charge cap (T462).  It waits on events, not
;; a timer (T465).  See desktop/build/root-helper/src/main.zig.
(define %root-helper-service
  (simple-service 'familiar-root-helper shepherd-root-service-type
    (list (shepherd-service
           (provision '(root-helper))
           (requirement '(user-processes))
           (documentation "Protect varv's controller and Router from earlyoom, cap heavy jobs' memory, and copy offload, DNS and earlyoom log lines for the user.")
           (start #~(make-forkexec-constructor
                     (list #$(file-append root-helper "/bin/root-helper")
                           "--user" "engstrand")
                     #:log-file "/var/log/root-helper.log"))
           (stop #~(make-kill-destructor))
           (respawn? #t)))))

;; elogind linger for engstrand (T315, T465): /run/user/1000 lives from boot to
;; shutdown, so the first login's Home Shepherd stays the only one and later
;; logins reuse it, instead of a quick re-login racing the previous login's
;; Shepherd for sockets and locks (docs/shepherd-multi-login.html).  Guix's
;; elogind-configuration has no linger field yet (PR 12720); elogind reads this
;; file, and creates the runtime directory for it at boot.  Restart the Home
;; Shepherd with home-shepherd-restart, since a re-login no longer does.
(define %elogind-linger-activation
  (simple-service 'familiar-elogind-linger activation-service-type
    #~(let ((dir "/var/lib/elogind/linger"))
        (for-each (lambda (d) (unless (file-exists? d) (mkdir d #o755)))
                  (list "/var/lib/elogind" dir))
        (close-port (open-file (string-append dir "/engstrand") "a")))))

;; vkms, the virtual KMS card segel's DRM tests drive (T361), built out of tree
;; as linux-asahi-vkms (modules/engstrand/asahi/kernel.scm).  Loaded by hand
;; with sudo modprobe vkms, it takes the Apple DCP's kind of planes from the
;; kernel arguments: a primary plane, overlay planes (eight; the DCP has one)
;; and no cursor plane, so segel's software cursor goes on an overlay.  (kmod reads module options
;; from /proc/cmdline for every modprobe; Guix's plain modprobe skips
;; /etc/modprobe.d.)  The udev rule moves the card off seat0 (before elogind's
;; 73-seat-late.rules), since the live segel, through wlroots, opens every seat0
;; card hot-plugged and would show an invisible output on it, and a display
;; manager would start a greeter on a new master-of-seat seat.  The card stays root:video 0660,
;; so a test segel opens it with LIBSEAT_BACKEND=noop.
(define %vkms-kernel-arguments
  '("vkms.enable_overlay=1" "vkms.enable_cursor=0" "vkms.enable_writeback=0"))

(define %vkms-seat-service
  (udev-rules-service 'vkms-seat
                      (udev-rule "72-vkms-seat.rules"
                                 (string-append
                                  "SUBSYSTEM==\"drm\", KERNEL==\"card[0-9]*\", KERNELS==\"vkms\", "
                                  "ENV{ID_SEAT}=\"seat-vkms\", TAG-=\"seat\", TAG-=\"master-of-seat\", TAG-=\"uaccess\"\n"))))

;; Guix's defaults that nothing here runs (T379): EDITOR is Tern, man stays
;; and Info goes, NetworkManager and iwd do Wi-Fi and DHCP, and Guix unpacks
;; .lz itself.  See docs/default-packages.html.
(define %unused-base-packages
  '("nano" "mg" "nvi" "info-reader" "wireless-tools" "dhcpcd" "lzip"))

(define %grub-keyboard-layout
  (keyboard-layout "us" #:options '("caps:ctrl_modifier" "terminate:ctrl_alt_bksp")))

(define* (make-base-os #:key root-uuid esp-uuid channels)
  (unless (and (string? root-uuid) (string? esp-uuid) (pair? channels))
    (error "Supply root/ESP UUIDs and pinned channels"))
  (operating-system
    (kernel linux-asahi)
    ;; linux-asahi-avd replaces the kernel's own apple_avd (it installs to
    ;; updates/, which depmod ranks first), with the omarchy-m1-video fixes
    ;; (T478).  Back to stock: drop it and make switch, or for one boot
    ;; sudo rmmod apple_avd && sudo insmod the kernel's apple-avd.ko.zst.
    ;; The beatdrop speaker stack (T492) also swaps in Gravity's macaudio,
    ;; whose speaker lease beatdropd holds; see (engstrand asahi beatdrop).
    (kernel-loadable-modules (append (list linux-asahi-ane linux-asahi-vkms linux-asahi-avd)
                                     (if (beatdrop?) (list linux-asahi-macaudio) '())))
    (kernel-arguments (cons* "net.ifnames=0" (append %vkms-kernel-arguments %default-kernel-arguments)))
    (host-name "asahi-guix")
    (timezone "Europe/London")
    (locale "en_US.utf8")
    (keyboard-layout (keyboard-layout "us"))
    (bootloader
     (bootloader-configuration
      (bootloader m1n1-u-boot-grub-bootloader-os-prepare)
      (targets '("/boot/efi"))
      (keyboard-layout %grub-keyboard-layout)))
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
            %base-file-systems))
    (packages
     (cons* flatpak/stable-exports ncurses
            brightnessctl alsa-utils network-manager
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
            %firewall-service
            %elogind-linger-activation
            %vkms-seat-service
            (udev-rules-service 'ane-accel
                                (udev-rule "70-ane-accel.rules"
                                           "SUBSYSTEM==\"accel\", GROUP=\"video\", MODE=\"0660\"\n"))
            ;; greetd with segel's Brygga greeter, tuigreet if segel fails (T370).
            %segel-greeter-service
            (service kernel-module-loader-service-type '("asahi" "appledrm"))
            (service zram-device-service-type
                     (zram-device-configuration
                      (size "8G")
                      ;; zstd stores the same pages in about a third less RAM than
                      ;; lzo-rle (docs/kernel-tuning.html).
                      (compression-algorithm 'zstd)
                      (priority 100)))
            (simple-service 'familiar-zram-sysctl sysctl-service-type
                            '(("vm.swappiness" . "100")
                              ("vm.page-cluster" . "0")))
            (service earlyoom-service-type
                     (earlyoom-configuration
                      (minimum-available-memory 10)
                      (minimum-free-swap 40)
                      ;; Only programs that hold real memory.  bb and Claude Code
                      ;; (ld-linux-aarch6, its loader's name) are many small
                      ;; processes, so preferring them kills dozens and spares the
                      ;; hog.  The controller and Router get oom_score_adj -500
                      ;; from %root-helper-service.
                      (prefer-regexp
                       "^(java|chromium|headless_shell)$")
                      (avoid-regexp
                       "^(segel|sway|Xwayland|greetd|roder|rex|shepherd|pipewire.*|wireplumber|beatdropd.*|elogind|dbus-daemon|guix-daemon)$")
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
            (service elogind-service-type)
            (service dbus-root-service-type)
            (service polkit-service-type)
            polkit-wheel-service
            (simple-service 'polkit-nm-global-dns polkit-service-type
                            (list %global-dns-polkit))
            (service udisks-service-type)
            (service upower-service-type)
            (service ntp-service-type)
            (service x11-socket-directory-service-type))
      (modify-services (cons* %udev-mtd-by-name-service
                              (service asahi-firmware-service-type)
                              ;; Prefer 5 GHz over 2.4 GHz when both bands are
                              ;; visible (e.g., dual-band SSIDs and roaming).
                              (service iwd-service-type
                                       (iwd-configuration
                                        (config
                                         (iwd-settings
                                          (extra-config
                                           '("[Rank]"
                                             "BandModifier5GHz=2.0"
                                             "BandModifier2_4GHz=0.5"))))))
                              (service network-manager-service-type
                                       (network-manager-configuration
                                        (shepherd-requirement '(iwd))
                                        (dns "dnsmasq")
                                        (dnsmasq-configuration-files
                                         `(("tailscale-control.conf" ,%tailscale-control-dns)))))
                              %base-services)
        (console-font-service-type config => (console-font-terminus config))
        (guix-service-type
         config => (guix-configuration
                     (inherit config)
                     (channels channels)
                     (authorized-keys (append (if %builder? (list %builder-signing-key) '())
                                              (guix-configuration-authorized-keys config)))
                     (substitute-urls (append (if %builder? (list %builder-publish-url) '())
                                              '("https://bordeaux.guix.gnu.org"
                                                "https://ci.guix.gnu.org")))
                     (build-machines (append %builder-machines
                                             (guix-configuration-build-machines config)))
                     (extra-options (list (string-append "--max-jobs=" %local-max-jobs)
                                          "--cores=4")))))))))
