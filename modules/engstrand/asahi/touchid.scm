;; Sovereign Hardware Identity: Touch ID (Aurora apple_sep) & biogate capability services.
;; See docs/touch-id-plan.html and docs/touch-id-capability-design.html.
(define-module (engstrand asahi touchid)
  #:use-module (engstrand asahi kernel)
  #:use-module (engstrand packages biogate)
  #:use-module (gnu home services)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu packages)
  #:use-module (gnu packages linux)
  #:use-module (gnu services)
  #:use-module (gnu services base)
  #:use-module (gnu services shepherd)
  #:use-module (gnu services sysctl)
  #:use-module (guix gexp)
  #:use-module (guix git-download)
  #:use-module (guix packages)
  #:use-module (guix utils)
  #:use-module (ice-9 textual-ports)
  #:export (%biogate?
            biogate?
            %touchid-kernel
            touchid-aurora-kernel?
            %touchid-os-uuid-args
            linux-aurora
            %ptrace-hardening-sysctl
            %mesa-calibration-activation
            apple-sep-loader-service-type
            biogate-service-type
            cap-execd-service-type
            home-bio-ssh-agent-service-type))

;; One-switch rollback for capability gating (biogate, cap-execd, root-helper v2).
(define %biogate? #t)
(define (biogate?) %biogate?)

;; Opt-in kernel switch: 'asahi (default safe kernel) or 'aurora (Touch ID apple_sep).
;; Flip to 'aurora after running `sudo desktop/bin/touchid-prep prep`.
(define %touchid-kernel 'asahi)
(define (touchid-aurora-kernel?) (eq? %touchid-kernel 'aurora))

;; Stable SEP OS identity derived from this J313's active Linux stub
;; (/proc/device-tree/chosen/asahi,efi-system-partition: ea8adc5b-ec2d-4df1-913b-f0f05ff85367).
;; NEVER change once enrolled; NEVER boot apple_sep from another APFS stub.
(define %touchid-os-uuid-args
  '("apple_sep.os_uuid_hi=0xea8adc5bec2d4df1"
    "apple_sep.os_uuid_lo=0x913bf0f05ff85367"))

(define %aurora-commit "85e255df9d40ea45d974802d49c78dc922549dad")
(define %aurora-hash "0bzil1y5lpfy5633jiz94ag914bvmjqncv9mngyyfz89kzikqk6a")

(define (option-line? line)
  (or (string-prefix? "CONFIG_" line)
      (and (string-prefix? "# CONFIG_" line)
           (string-suffix? " is not set" line))))

;; Reuse the exact J313 kernel.config plus CONFIG_TRUSTED_KEYS=y and CONFIG_ENCRYPTED_KEYS=y
;; required by Aurora's apple_sep key store bring-up.
(define %aurora-kernel-options
  (plain-file
   "linux-aurora.config"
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
    "CONFIG_TRUSTED_KEYS=y\n"
    "CONFIG_ENCRYPTED_KEYS=y\n")))

(define %aurora-source
  (origin
    (method git-fetch)
    (uri (git-reference
          (url "https://github.com/aurora-silicon/linux")
          (commit %aurora-commit)))
    (file-name (git-file-name "linux-aurora-source" (string-take %aurora-commit 9)))
    (sha256 (base32 %aurora-hash))
    (patches (list (search-patch "linux-libre-fix-arm64-bin-sh.patch")))))

;; Opt-in Aurora Silicon Linux 7.3 kernel with apple_sep (Mesa Touch ID on J313/T8103).
;; Builds with Guix's stock rust-bindgen-cli 0.73.2 by marking efi_guid_t and ns_common opaque.
(define linux-aurora
  (package
    (inherit linux-asahi)
    (name "linux-aurora")
    (version (string-append "7.3-aurora-" (string-take %aurora-commit 7)))
    (source %aurora-source)
    (arguments
     (substitute-keyword-arguments (package-arguments linux-asahi)
       ((#:phases phases '%standard-phases)
        #~(modify-phases #$phases
            (add-after 'unpack 'fix-aurora-bindgen-layout
              (lambda _
                (let ((port (open-file "rust/bindgen_parameters" "a")))
                  (display "\n--opaque-type efi_guid_t\n" port)
                  (display "--opaque-type ns_common\n" port)
                  (display "--opaque-type ns_common__bindgen_ty_.*\n" port)
                  (close-port port))))
            ;; Aurora renames the AGX DRM driver to "aurora", but its uapi is a
            ;; strict superset of asahi_drm.h and stock Mesa (GL kmsro, agx_device,
            ;; honeykrisp) only binds a device named "asahi". Keep that name so
            ;; segel and its clients get the GPU instead of a blank software path.
            (add-after 'unpack 'keep-asahi-drm-driver-name
              (lambda _
                (substitute* "drivers/gpu/drm/asahi/driver.rs"
                  (("name: c\"aurora\",") "name: c\"asahi\","))
                (invoke "grep" "-q" "name: c\"asahi\","
                        "drivers/gpu/drm/asahi/driver.rs")))
            (replace 'configure
              (lambda* (#:key (make-flags '()) #:allow-other-keys)
                (setenv "EXTRAVERSION" "-aurora")
                (let ((defconfig "arch/arm64/configs/guix_defconfig"))
                  (copy-file #$%aurora-kernel-options defconfig)
                  (chmod defconfig #o644)
                  (apply invoke "make" "guix_defconfig" make-flags)
                  (verify-config ".config" #$%aurora-kernel-options))))))))
    (home-page "https://github.com/aurora-silicon/linux")
    (synopsis "Aurora Silicon Linux kernel with Apple SEP / Touch ID for J313")))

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
                 (when (and (file-exists? iboot) (file-exists? cal))
                   (let ((rc (status:exit-val
                              (system* #$(file-append kmod "/bin/modprobe") "apple_sep"))))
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

(define %biogate-shepherd-services
  (list
   (shepherd-service
    (provision '(biogate))
    (requirement '(user-processes))
    (documentation "biogate: root-owned Touch ID and WebAuthn capability minter.")
    (respawn? #t)
    (respawn-delay 2)
    (start #~(make-forkexec-constructor
              (list #$(file-append biogate "/bin/biogate")
                    "daemon"
                    "--run-dir" "/run/biogate"
                    "--uid" "1000"
                    "--webauthn-port" "8767")
              #:resource-limits '((memlock #f #f))
              #:log-file "/var/log/biogate.log"))
    (stop #~(make-kill-destructor)))))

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

(define (home-bio-ssh-agent-shepherd-services _)
  (list
   (shepherd-service
    (provision '(bio-ssh-agent))
    (modules '((shepherd support)))
    (requirement '())
    (documentation "bio-ssh-agent: biogate-gated OpenSSH agent for SSH and jj signing.")
    (respawn? #t)
    (respawn-delay 2)
    (start #~(make-forkexec-constructor
              (list #$(file-append biogate "/bin/bio-ssh-agent")
                    "--socket" (string-append (or (getenv "XDG_RUNTIME_DIR")
                                                  (format #f "/run/user/~a" (getuid)))
                                              "/bio-ssh-agent.sock")
                    "--biogate-socket" "/run/biogate/req.sock"
                    "--biogate-pubkey" "/run/biogate/pubkey")
              #:log-file (string-append %user-log-dir "/bio-ssh-agent.log")))
    (stop #~(make-kill-destructor)))))

(define home-bio-ssh-agent-service-type
  (service-type
   (name 'bio-ssh-agent)
   (extensions
    (list (service-extension home-shepherd-service-type
                             home-bio-ssh-agent-shepherd-services)))
   (default-value #f)
   (description "Run bio-ssh-agent Home Shepherd service.")))
