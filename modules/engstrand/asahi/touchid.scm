;; Sovereign Hardware Identity: Touch ID (Aurora apple_sep) & biogate capability services.
;; See docs/touch-id-plan.html and docs/touch-id-capability-design.html.
(define-module (engstrand asahi touchid)
  #:use-module (engstrand asahi kernel)
  #:use-module (engstrand packages biogate)
  #:use-module (engstrand services tailscale)
  #:use-module (gnu home services)
  #:use-module (gnu packages)
  #:use-module (gnu packages admin)
  #:use-module (gnu packages linux)
  #:use-module (gnu services)
  #:use-module (gnu services base)
  #:use-module (gnu services shepherd)
  #:use-module (gnu services sysctl)
  #:use-module (gnu system shadow)
  #:use-module (guix gexp)
  #:use-module (guix git-download)
  #:use-module (guix packages)
  #:use-module (guix utils)
  #:use-module (ice-9 textual-ports)
  #:export (%biogate?
            biogate?
            %touchid-kernel?
            touchid-kernel?
            %touchid-os-uuid-args
            linux-asahi-touchid
            %ptrace-hardening-sysctl
            %mesa-calibration-activation
            apple-sep-loader-service-type
            biogate-service-type
            cap-execd-service-type
            bio-ssh-agent-service-type
            home-bio-ssh-agent-service-type))

;; One-switch rollback for capability gating (biogate, cap-execd, root-helper v2).
(define %biogate? #t)
(define (biogate?) %biogate?)

;; Opt-in kernel switch: #f uses stock linux-asahi; #t uses linux-asahi-touchid
;; (stock linux-asahi 7.3.7-1 with ONLY Aurora's apple_sep Touch ID grafted in).
(define %touchid-kernel? #t)
(define (touchid-kernel?) %touchid-kernel?)

;; Stable SEP OS identity derived from this J313's active Linux stub
;; (/proc/device-tree/chosen/asahi,efi-system-partition: ea8adc5b-ec2d-4df1-913b-f0f05ff85367).
;; NEVER change once enrolled; NEVER boot apple_sep from another APFS stub.
(define %touchid-os-uuid-args
  '("apple_sep.os_uuid_hi=0xea8adc5bec2d4df1"
    "apple_sep.os_uuid_lo=0x913bf0f05ff85367"))

;; Pinned Aurora Silicon Linux checkout used SOLELY as a source of apple_sep
;; Touch ID driver files; the kernel itself remains stock linux-asahi 7.3.7-1.
(define %aurora-commit "85e255df9d40ea45d974802d49c78dc922549dad")
(define %aurora-hash "0bzil1y5lpfy5633jiz94ag914bvmjqncv9mngyyfz89kzikqk6a")

(define (option-line? line)
  (or (string-prefix? "CONFIG_" line)
      (and (string-prefix? "# CONFIG_" line)
           (string-suffix? " is not set" line))))

;; Reuse the exact J313 kernel.config plus the options required by apple_sep
;; (OF_DYNAMIC for sensor DT bring-up, TRUSTED_KEYS/ENCRYPTED_KEYS for key store).
(define %touchid-kernel-options
  (plain-file
   "linux-asahi-touchid.config"
   (string-append
    (string-join
     (filter option-line?
             (map string-trim-both
                  (string-split
                   (call-with-input-file
                       (search-path %load-path "engstrand/asahi/kernel.config")
                     get-string-all)
                   #\newline)))
     "\n" 'suffix)
    "CONFIG_OF_DYNAMIC=y\n"
    "CONFIG_TRUSTED_KEYS=y\n"
    "CONFIG_ENCRYPTED_KEYS=y\n")))

(define %aurora-source
  (origin
    (method git-fetch)
    (uri (git-reference
          (url "https://github.com/aurora-silicon/linux")
          (commit %aurora-commit)))
    (file-name (git-file-name "linux-aurora-source" (string-take %aurora-commit 9)))
    (sha256 (base32 %aurora-hash))))

(define %touchid-patch
  (local-file
   (canonicalize-path
    (search-path %load-path
                 "engstrand/asahi/patches/linux-asahi-touchid.patch"))))

;; Exact list of Touch ID (apple_sep) files lifted from %aurora-source into
;; stock linux-asahi 7.3.7-1. Nothing else (no aurora GPU, DCP, sleep, etc.).
(define %aurora-touchid-files
  '("drivers/soc/apple/attach.rs"
    "drivers/soc/apple/attach_shim.c"
    "drivers/soc/apple/bio.rs"
    "drivers/soc/apple/bio_shim.c"
    "drivers/soc/apple/bio_shim_test.c"
    "drivers/soc/apple/catacomb.rs"
    "drivers/soc/apple/control.rs"
    "drivers/soc/apple/crypto_shim.c"
    "drivers/soc/apple/der.rs"
    "drivers/soc/apple/diag.rs"
    "drivers/soc/apple/diag_shim.c"
    "drivers/soc/apple/dt.rs"
    "drivers/soc/apple/fv.rs"
    "drivers/soc/apple/fv_shim.c"
    "drivers/soc/apple/hibe.rs"
    "drivers/soc/apple/hwrng.rs"
    "drivers/soc/apple/hwrng_shim.c"
    "drivers/soc/apple/image.rs"
    "drivers/soc/apple/key.rs"
    "drivers/soc/apple/keybag.rs"
    "drivers/soc/apple/keybag_identity.rs"
    "drivers/soc/apple/os_identity.rs"
    "drivers/soc/apple/p256_shim.c"
    "drivers/soc/apple/pm.rs"
    "drivers/soc/apple/pm_shim.c"
    "drivers/soc/apple/pnon.rs"
    "drivers/soc/apple/profile.rs"
    "drivers/soc/apple/proto.rs"
    "drivers/soc/apple/ratelimit.rs"
    "drivers/soc/apple/refkey.rs"
    "drivers/soc/apple/refkey_seal.rs"
    "drivers/soc/apple/registration.rs"
    "drivers/soc/apple/rxring.rs"
    "drivers/soc/apple/sbio.rs"
    "drivers/soc/apple/scrd.rs"
    "drivers/soc/apple/sensor.rs"
    "drivers/soc/apple/sensor_shim.c"
    "drivers/soc/apple/sensor_shim_test.c"
    "drivers/soc/apple/sep.rs"
    "drivers/soc/apple/sep_ioctl_test.c"
    "drivers/soc/apple/sha_shim.c"
    "drivers/soc/apple/shim.h"
    "drivers/soc/apple/shim.rs"
    "drivers/soc/apple/shmem.rs"
    "drivers/soc/apple/skdl.rs"
    "drivers/soc/apple/sks.rs"
    "drivers/soc/apple/sse.rs"
    "drivers/soc/apple/stac.rs"
    "drivers/soc/apple/store.rs"
    "drivers/soc/apple/store_shim.c"
    "drivers/soc/apple/transfer.rs"
    "drivers/soc/apple/trusted.rs"
    "drivers/soc/apple/trusted_shim.c"
    "drivers/soc/apple/userbag.rs"
    "drivers/soc/apple/work_shim.c"
    "drivers/soc/apple/xarm.rs"
    "drivers/soc/apple/xart_apfs.rs"
    "drivers/soc/apple/xart_guard.rs"
    "drivers/soc/apple/xart_store.rs"
    "drivers/spi/spi-apple.c"
    "drivers/spi/spi-apple-test.c"
    "include/keys/trusted-type.h"
    "include/linux/apple-sep-fv.h"
    "include/uapi/linux/apple-sep.h"
    "rust/helpers/suspend.c"
    "security/keys/trusted-keys/trusted_core.c"))

;; Stock linux-asahi 7.3.7-1 with ONLY Aurora's Touch ID (apple_sep) grafted in.
;; Keeps stock asahi.ko GPU driver (compatible with upstream Mesa 26.2.6),
;; stock appledrm display driver, and stock Asahi subsystems.
(define linux-asahi-touchid
  (package
    (inherit linux-asahi)
    (name "linux-asahi-touchid")
    (version (string-append (package-version linux-asahi) "-touchid"))
    (arguments
     (substitute-keyword-arguments (package-arguments linux-asahi)
       ((#:phases phases '%standard-phases)
        #~(modify-phases #$phases
            (add-after 'unpack 'graft-aurora-touchid
              (lambda _
                (let ((aurora #$%aurora-source))
                  (for-each
                   (lambda (rel)
                     (let ((src (string-append aurora "/" rel)))
                       (mkdir-p (dirname rel))
                       (copy-file src rel)
                       (chmod rel #o644)))
                   '#$%aurora-touchid-files))
                ;; M1/linux-asahi does not carry Aurora's M4 deep-sleep or DART
                ;; sleep-restore subsystems; stub those unreachable callbacks
                ;; (guarded by CONFIG_APPLE_SOC_SLEEP which is disabled here).
                (substitute* "drivers/soc/apple/pm_shim.c"
                  (("#include <linux/soc/apple/dart\\.h>")
                   (string-append
                    "static inline int apple_dart_sleep_prepare(struct device *dev) { return -ENODEV; }\n"
                    "static inline void apple_dart_sleep_restore(struct device *dev) {}"))
                  (("#include <linux/soc/apple/sleep\\.h>")
                   (string-append
                    "static inline int apple_sleep_enclave_register(struct device *dev, "
                    "int (*stop)(void *), void *data) { return -EOPNOTSUPP; }\n"
                    "static inline void apple_sleep_enclave_unregister(struct device *dev) {}")))
                ;; Linux 7.3.7 bindgen emits dma_data_direction as a newtype enum.
                (substitute* "drivers/soc/apple/sep.rs"
                  (("bindings::dma_data_direction_DMA_TO_DEVICE")
                   "bindings::dma_data_direction::DMA_TO_DEVICE"))
                (invoke "patch" "-p1" "--fuzz=0" "--no-backup-if-mismatch"
                        "-i" #$%touchid-patch)))
            (replace 'configure
              (lambda* (#:key (make-flags '()) #:allow-other-keys)
                (setenv "EXTRAVERSION" "-asahi-touchid")
                (let ((defconfig "arch/arm64/configs/guix_defconfig"))
                  (copy-file #$%touchid-kernel-options defconfig)
                  (chmod defconfig #o644)
                  (apply invoke "make" "guix_defconfig" make-flags)
                  (verify-config ".config" #$%touchid-kernel-options))))))))
    (synopsis "Asahi Linux kernel with Aurora Touch ID (apple_sep) only")))

;; Enforce Zone A (uid=1000 Workers) -> Zone B (segel / varv-super) boundary
;; against same-UID ptrace / /proc/<pid>/mem tampering.
(define %ptrace-hardening-sysctl
  (simple-service 'familiar-ptrace-hardening sysctl-service-type
                  '(("kernel.yama.ptrace_scope" . "2"))))

;; Copy per-machine factory Mesa calibration into tmpfs firmware path at boot
;; without ever placing it in world-readable /gnu/store.
(define %mesa-calibration-activation
  (simple-service
   'familiar-mesa-calibration activation-service-type
   (with-imported-modules '((guix build utils))
     #~(begin
         (use-modules (guix build utils))
         (let ((src "/var/lib/touchid/mesacal-j313.bin")
               (dst-dir "/run/asahi-guix/firmware/apple")
               (dst "/run/asahi-guix/firmware/apple/mesacal-j313.bin"))
           (when (file-exists? src)
             (mkdir-p dst-dir)
             (copy-file src dst)
             (chmod dst #o644)))))))

;; One-shot Shepherd loader for Aurora's apple_sep module (replaces aurora-sep-load.sh).
;; Never reloads apple_sep; reboot to retry.
(define %apple-sep-loader-services
  (list
   (shepherd-service
    (provision '(apple-sep))
    (requirement '(udev file-systems))
    (one-shot? #t)
    (documentation "Load Aurora apple_sep Touch ID module once iBootSystemContainer and mesacal are ready.")
    (start #~(lambda _
               (let ((iboot "/dev/disk/by-partlabel/iBootSystemContainer")
                     (cal "/run/asahi-guix/firmware/apple/mesacal-j313.bin")
                     (dev "/dev/sep-bio"))
                 (let wait-iboot ((n 0))
                   (when (and (< n 15) (not (file-exists? iboot)))
                     (sleep 1)
                     (wait-iboot (+ n 1))))
                 (when (and (file-exists? iboot) (file-exists? cal))
                   (let ((rc (status:exit-val
                              (system* #$(file-append kmod "/bin/modprobe")
                                       "-d" "/run/booted-system/kernel"
                                       "apple_sep"))))
                     (when (zero? rc)
                       (let loop ((n 0))
                         (when (and (< n 60) (not (file-exists? dev)))
                           (sleep 1)
                           (loop (+ n 1)))))))
                 #t))))))

(define apple-sep-loader-service-type
  (service-type
   (name 'apple-sep-loader)
   (extensions
    (list (service-extension shepherd-root-service-type (const %apple-sep-loader-services))))
   (default-value #f)
   (description "Load Aurora apple_sep module at boot when calibration and xART storage are ready.")))

(define %biogate-https-port 8446)
(define %biogate-rp-id "asahi-guix.tailbf68ad.ts.net")
(define %biogate-origin
  (string-append "https://" %biogate-rp-id ":" (number->string %biogate-https-port)))

(define %biogate-shepherd-services
  (list
   (shepherd-service
    (provision '(biogate))
    (requirement '(user-processes))
    (documentation "biogate: root-owned Touch ID and WebAuthn capability minter.")
    (respawn? #t)
    (respawn-delay 2)
    (start #~(lambda args
               ;; Guix picks the agent's uid when it makes the account.
               (define agent-uid
                 (number->string (passwd:uid (getpwnam "bio-ssh-agent"))))
               (apply
                (make-forkexec-constructor
                 (list #$(file-append biogate "/bin/biogate")
                       "daemon"
                       "--run-dir" "/run/biogate"
                       "--uid" "1000"
                       "--agent-uid" agent-uid
                       "--webauthn-port" "8767"
                       "--webauthn-rp-id" #$%biogate-rp-id
                       "--webauthn-origin" #$%biogate-origin
                       "--passkey-path" "/var/lib/touchid/passkey"
                       ;; Hex Ed25519 public key of the phone (agents-gw phones[].approval);
                       ;; without it /api/approve-signed answers 403.
                       "--approval-key" "/var/lib/touchid/approval-key"
                       ;; Only these segels get the trust phrase and prompts. biogate
                       ;; hashes what each path points to when a peer connects, so the
                       ;; current system's segel (where segel-session restarts onto after
                       ;; a switch) and the booted one (the session from boot) both match.
                       "--sao-exe" "/run/current-system/profile/bin/segel"
                       "--sao-exe" "/run/booted-system/profile/bin/segel"
                       ;; `biogate rearm` ends a Touch ID lockout once this accepts the password.
                       "--password-check" #$(file-append linux-pam "/sbin/unix_chkpwd")
                       "--password-user" "engstrand"
                       "--boot-pw-cleared")
                 #:resource-limits '((memlock #f #f))
                 #:log-file "/var/log/biogate.log")
                args)))
    (stop #~(make-kill-destructor)))
   ;; tailscaled denies `tailscale serve` to non-operator users, so run as root.
   (tailscale-one-shot
    'biogate-serve
    "Publish biogate Face ID WebAuthn approval UI on the tailnet over HTTPS (:8446, never funnel)."
    "serve" "--bg"
    (string-append "--https=" (number->string %biogate-https-port))
    "http://127.0.0.1:8767")))

(define biogate-service-type
  (service-type
   (name 'biogate)
   (extensions
    (list (service-extension shepherd-root-service-type (const %biogate-shepherd-services))
          (service-extension profile-service-type (const (list biogate)))))
   (default-value #f)
   (description "Run biogate root daemon for action-bound CapTokenV1 minting.")))

(define %cap-execd-shepherd-services
  (list
   (shepherd-service
    (provision '(cap-execd))
    (requirement '(biogate user-processes))
    (documentation "cap-execd: capability-gated privileged runner for switch, herd, and iptables.")
    (respawn? #t)
    (respawn-delay 2)
    (start #~(make-forkexec-constructor
              (list #$(file-append biogate "/bin/cap-execd")
                    "--socket" "/run/cap-execd/socket"
                    "--pubkey" "/run/biogate/pubkey"
                    "--uid" "1000")
              #:log-file "/var/log/cap-execd.log"))
    (stop #~(make-kill-destructor)))))

(define cap-execd-service-type
  (service-type
   (name 'cap-execd)
   (extensions
    (list (service-extension shepherd-root-service-type (const %cap-execd-shepherd-services))))
   (default-value #f)
   (description "Run cap-execd narrow capability-gated privileged executor.")))

(define %bio-ssh-agent-state-dir "/var/lib/bio-ssh-agent")
(define %bio-ssh-agent-run-dir "/run/bio-ssh-agent")
(define %bio-ssh-agent-socket (string-append %bio-ssh-agent-run-dir "/socket"))

;; Its own user, so that no uid 1000 process can read the key and sign without a touch.
(define %bio-ssh-agent-accounts
  (list (user-group (name "bio-ssh-agent") (system? #t))
        (user-account
         (name "bio-ssh-agent")
         (group "bio-ssh-agent")
         (system? #t)
         (comment "Touch ID gated SSH and jj signing key")
         (home-directory %bio-ssh-agent-state-dir)
         (create-home-directory? #f)
         (shell (file-append shadow "/sbin/nologin")))))

;; 0755: jj and ssh-keygen read the public key there. The key itself is 0600.
(define %bio-ssh-agent-activation
  (with-imported-modules '((guix build utils))
    #~(begin
        (use-modules (guix build utils))
        (let ((user (getpwnam "bio-ssh-agent")))
          (for-each (lambda (dir)
                      (mkdir-p dir)
                      (chown dir (passwd:uid user) (passwd:gid user))
                      (chmod dir #o755))
                    '(#$%bio-ssh-agent-state-dir #$%bio-ssh-agent-run-dir))))))

(define %bio-ssh-agent-shepherd-services
  (list
   (shepherd-service
    (provision '(bio-ssh-agent))
    (requirement '(biogate user-processes))
    (documentation "bio-ssh-agent: biogate-gated OpenSSH agent for SSH and jj signing.")
    (respawn? #t)
    ;; Until `sudo -u bio-ssh-agent bio-ssh-agent init` has run, every start exits at once.
    (respawn-limit #~'(5 . 60))
    (respawn-delay 2)
    (start #~(make-forkexec-constructor
              (list #$(file-append biogate "/bin/bio-ssh-agent")
                    "--socket" #$%bio-ssh-agent-socket
                    "--key-file" #$(string-append %bio-ssh-agent-state-dir "/key")
                    "--uid" "1000"
                    "--biogate-socket" "/run/biogate/req.sock"
                    "--biogate-pubkey" "/run/biogate/pubkey")
              #:user "bio-ssh-agent"
              #:group "bio-ssh-agent"
              #:log-file "/var/log/bio-ssh-agent.log"))
    (stop #~(make-kill-destructor)))))

(define bio-ssh-agent-service-type
  (service-type
   (name 'bio-ssh-agent)
   (extensions
    (list (service-extension account-service-type (const %bio-ssh-agent-accounts))
          (service-extension activation-service-type (const %bio-ssh-agent-activation))
          (service-extension shepherd-root-service-type (const %bio-ssh-agent-shepherd-services))))
   (default-value #f)
   (description "Run bio-ssh-agent as its own system user.")))

(define home-bio-ssh-agent-service-type
  (service-type
   (name 'bio-ssh-agent)
   (extensions
    (list (service-extension home-environment-variables-service-type
                             (const `(("SSH_AUTH_SOCK" . ,%bio-ssh-agent-socket))))))
   (default-value #f)
   (description "Point SSH_AUTH_SOCK at the system's bio-ssh-agent.")))
