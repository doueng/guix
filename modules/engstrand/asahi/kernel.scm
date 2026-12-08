;; The Asahi Linux kernel, with its config in kernel.config next to this file.
;; Build recipe and initrd module list from the asahi-guix channel
;; (https://codeberg.org/asahi-guix/channel, b9132769), GPL-3.0-or-later.
(define-module (engstrand asahi kernel)
  #:use-module (gnu packages)
  #:use-module (gnu packages compression)
  #:use-module (gnu packages cpio)
  #:use-module (gnu packages linux)
  #:use-module (gnu packages llvm)
  #:use-module (gnu packages ncurses)
  #:use-module (gnu packages python)
  #:use-module (gnu packages rust)
  #:use-module (gnu packages rust-apps)
  #:use-module (guix build-system gnu)
  #:use-module (guix build-system linux-module)
  #:use-module (guix gexp)
  #:use-module (guix git-download)
  #:use-module ((guix licenses) #:prefix license:)
  #:use-module (guix packages)
  #:use-module (guix utils)
  #:use-module (ice-9 textual-ports)
  #:use-module (srfi srfi-1)
  #:export (linux-asahi
            linux-asahi-vkms
            %asahi-initrd-modules))

;; Bump by changing these three and building on guix-builder; tags are listed
;; at https://github.com/AsahiLinux/linux/tags.
(define %version "7.3.7")
(define %revision "1")
(define %hash "14i1jq6s3fw67b13x0m59w8ics11q7ik0capq18zs3as7xljh476")

;; Only kernel.config's option lines reach the derivation, so editing a comment
;; or a blank line never rebuilds the kernel.  "# CONFIG_X is not set" is an
;; option, not a comment.
(define (option-line? line)
  (or (string-prefix? "CONFIG_" line)
      (and (string-prefix? "# CONFIG_" line)
           (string-suffix? " is not set" line))))

(define %kernel-options
  (plain-file "linux-asahi.config"
              (string-join
               (filter option-line?
                       (map string-trim-both
                            (string-split
                             (call-with-input-file
                                 (search-path %load-path
                                              "engstrand/asahi/kernel.config")
                               get-string-all)
                             #\newline)))
               "\n" 'suffix)))

(define %source
  (let ((tag (string-append "asahi-" %version "-" %revision)))
    (origin
      (method git-fetch)
      (uri (git-reference
            (url "https://github.com/AsahiLinux/linux")
            (commit tag)))
      (file-name (git-file-name "linux-source" tag))
      (sha256 (base32 %hash))
      ;; The second patch keeps bindgen's layout assertions, so the build fails
      ;; when a Rust binding's size, alignment or field offsets differ from C,
      ;; and makes the types bindgen gets wrong opaque.  See
      ;; docs/bindgen-schedstats.html.
      (patches
       (list (search-patch "linux-libre-fix-arm64-bin-sh.patch")
             (local-file "patches/linux-asahi-bindgen-layout.patch"))))))

;; Like customize-linux, but the build checks only that kernel.config's own
;; options survive make guix_defconfig, not every line of arm64 defconfig, so
;; one "# CONFIG_ARCH_FOO is not set" drops a whole area without listing each
;; driver under it.
(define linux-asahi
  (let ((base linux-libre-arm64-generic))
    (package
      (inherit base)
      (name "linux-asahi")
      (version (string-append %version "-" %revision))
      (source %source)
      (arguments
       (substitute-keyword-arguments (package-arguments base)
         ((#:imported-modules modules %default-gnu-imported-modules)
          `((guix build kconfig) ,@modules))
         ((#:modules modules)
          `((guix build kconfig) (ice-9 textual-ports) ,@modules))
         ;; A bare -l lifts the --max-load=<cores> that gnu-build-system adds,
         ;; which kept about 2 of guix-builder's 4 cores busy
         ;; (docs/kernel-build-speed.html).
         ((#:make-flags flags #~'())
          #~(append #$flags '("-l")))
         ((#:phases phases '%standard-phases)
          #~(modify-phases #$phases
              (replace 'configure
                (lambda _
                  (setenv "EXTRAVERSION" "-asahi")
                  (let ((defconfig "arch/arm64/configs/guix_defconfig"))
                    (rename-file "arch/arm64/configs/defconfig" defconfig)
                    (modify-defconfig defconfig
                                      (list (call-with-input-file #$%kernel-options
                                              (lambda (port)
                                                (get-string-all port)))))
                    (invoke "make" "guix_defconfig")
                    (verify-config ".config" #$%kernel-options))))
              (add-before 'configure 'configure-rust
                (lambda* (#:key inputs #:allow-other-keys)
                  (let ((clang (search-input-file inputs "bin/clang")))
                    (setenv "BINDGEN" (search-input-file inputs "bin/bindgen"))
                    (setenv "CC" clang)
                    (setenv "LIBCLANG_PATH"
                            (string-append (dirname (dirname clang)) "/lib"))
                    (setenv "RUSTC" (search-input-file inputs "bin/rustc"))
                    (setenv "RUST_LIB_SRC"
                            (search-input-directory
                             inputs "lib/rustlib/src/rust/library")))))))))
      (native-inputs
       (modify-inputs (package-native-inputs base)
         (prepend clang-19
                  dwarves
                  cpio
                  ncurses
                  python
                  rust
                  `(,rust "rust-src")
                  `(,rust "tools")
                  rust-bindgen-cli
                  zstd)))
      (home-page "https://asahilinux.org")
      (synopsis "Linux for Apple Silicon Macs")
      (description "The Asahi Linux kernel for Apple Silicon Macs, configured
by the defconfig fragment kernel.config."))))

;; vkms, the virtual KMS card segel's DRM tests drive (T361), built outside the
;; kernel from the same source, so a vkms change takes seconds instead of a
;; kernel build.  The kernel keeps what vkms selects: DRM_KMS_HELPER,
;; DRM_GEM_SHMEM_HELPER and DRM_CLIENT_SELECTION through DRM_SIMPLEDRM=y, and
;; CONFIGFS_FS.
(define %vkms-source
  (computed-file "linux-asahi-vkms-source"
                 (with-imported-modules '((guix build utils))
                   #~(begin
                       (use-modules (guix build utils))
                       (copy-recursively
                        #$(file-append %source "/drivers/gpu/drm/vkms")
                        #$output)))))

(define linux-asahi-vkms
  (package
    (name "linux-asahi-vkms")
    (version (package-version linux-asahi))
    (source %vkms-source)
    (build-system linux-module-build-system)
    (arguments
     (list #:linux linux-asahi
           #:tests? #f
           #:make-flags #~'("CONFIG_DRM_VKMS=m")))
    (supported-systems '("aarch64-linux"))
    (home-page "https://docs.kernel.org/gpu/vkms.html")
    (synopsis "Virtual KMS driver for linux-asahi")
    (description "The @code{vkms} module: a virtual display card with atomic
planes, for testing compositors without real display hardware.")
    (license license:gpl2)))

(define %asahi-initrd-modules
  ;; macsmc must load before nvme-apple, which needs its power domains.
  '("macsmc" "macsmc-power" "macsmc-hwmon" "macsmc-reboot" "macsmc-input"
    "nvme-apple"
    "pinctrl-apple-gpio"
    "apple-dart" "dwc3-apple" "gpio-macsmc" "i2c-pasemi-platform"
    "nvmem-apple-efuses" "pcie-apple" "phy-apple-atc" "tps6598x"
    "spi-apple" "spi-hid-apple" "spi-hid-apple-of"
    "apple_nvmem_spmi" "rtc-macsmc" "spmi-apple-controller"
    "apple-dockchannel" "apple-rtkit-helper" "dockchannel-hid"
    "dm-crypt" "hid-apple" "vfat" "nls_iso8859-1" "virtio-gpu"))
