;; Derived from asahi-guix channel (https://codeberg.org/asahi-guix/channel, b9132769), GPL-3.0-or-later.
(define-module (engstrand asahi kernel)
  #:use-module (gnu packages)
  #:use-module (gnu packages algebra)
  #:use-module (gnu packages compression)
  #:use-module (gnu packages linux)
  #:use-module (gnu packages llvm)
  #:use-module (gnu packages perl)
  #:use-module (gnu packages rust)
  #:use-module (gnu packages rust-apps)
  #:use-module (guix build-system)
  #:use-module (guix build-system gnu)
  #:use-module (guix build-system linux-module)
  #:use-module (guix download)
  #:use-module (guix gexp)
  #:use-module (guix git-download)
  #:use-module ((guix licenses) #:prefix license:)
  #:use-module (guix packages)
  #:use-module (guix utils)
  #:use-module (ice-9 textual-ports)
  #:use-module (srfi srfi-1)
  #:export (asahi-module-build-system
            linux-asahi
            thinlto-kernel
            linux-asahi-lto
            make-vkms-module
            make-avd-module
            make-macaudio-module
            linux-asahi-vkms
            linux-asahi-avd
            linux-asahi-macaudio
            %asahi-initrd-modules))

(define %version "7.3.7")
(define %revision "1")
(define %hash "14i1jq6s3fw67b13x0m59w8ics11q7ik0capq18zs3as7xljh476")

(define %j313-dtb "apple/t8103-j313.dtb")

;; Guix patches pahole to -j1 under SOURCE_DATE_EPOCH; drop it and use reproducible_build in Makefile.btf.
(define dwarves/parallel
  (package
    (inherit dwarves)
    (name "dwarves-parallel")
    (source
     (origin
       (inherit (package-source dwarves))
       (patches (remove (lambda (p)
                          (let ((s (if (string? p) p (or (local-file-name p) ""))))
                            (or (string-contains s "reproducib")
                                (string-contains s "pahole")
                                (string-contains s "source-date"))))
                        (origin-patches (package-source dwarves))))))))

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
      (patches
       (list (search-patch "linux-libre-fix-arm64-bin-sh.patch")
             (local-file
              (canonicalize-path
               (search-path %load-path
                            "engstrand/asahi/patches/linux-asahi-bindgen-layout.patch"))))))))

(define linux-asahi
  (let ((base linux-libre-arm64-generic))
    (package
      (inherit base)
      (name "linux-asahi")
      (version (string-append %version "-" %revision))
      (source %source)
      (outputs '("out" "module-builder"))
      (arguments
       (substitute-keyword-arguments (package-arguments base)
         ((#:imported-modules modules %default-gnu-imported-modules)
          `((guix build kconfig) ,@modules))
         ((#:modules modules)
          `((guix build kconfig) ,@modules))
         ;; Bare -l clears gnu-build-system's --max-load=<cores>; ld.lld links in parallel.
         ;; Target Apple M1's ARMv8.4 ISA (LSE/CRC32/RCPC2/FlagM) under GCC 14 and Clang;
         ;; KBUILD_CFLAGS's -mgeneral-regs-only remains in effect for kernel code.
         ((#:make-flags flags #~'())
          #~(append #$flags '("-l" "LD=ld.lld" "KCFLAGS=-march=armv8.4-a")))
         ((#:phases phases '%standard-phases)
          #~(modify-phases #$phases
              (delete 'patch-usr-bin-file)
              (add-after 'unpack 'enable-reproducible-parallel-btf
                (lambda _
                  (substitute* "scripts/Makefile.btf"
                    (("consistent_func")
                     "consistent_func,reproducible_build"))))
              (replace 'patch-source-shebangs
                (lambda _
                  (for-each
                   (lambda (dir)
                     (for-each patch-shebang
                               (find-files dir
                                           (lambda (_file stat)
                                             (eq? 'regular (stat:type stat)))
                                           #:stat lstat)))
                   '("scripts" "tools" "arch/arm64" "usr" "kernel" "certs"))))
              (replace 'patch-generated-file-shebangs
                (lambda _
                  (patch-makefile-SHELL "Makefile")
                  (for-each
                   (lambda (dir)
                     (for-each
                      patch-shebang
                      (find-files dir
                                  (lambda (_file stat)
                                    (and (eq? 'regular (stat:type stat))
                                         (not (zero? (logand (stat:mode stat) #o100)))))
                                  #:stat lstat)))
                   '("scripts" "tools" "arch/arm64" "usr" "kernel" "certs"))))
              (add-before 'configure 'configure-rust
                (lambda* (#:key inputs #:allow-other-keys)
                  ;; Override Guix's default ZSTD_CLEVEL=19 for faster module compression.
                  (setenv "ZSTD_CLEVEL" "6")
                  (let ((clang (search-input-file inputs "bin/clang")))
                    (setenv "BINDGEN" (search-input-file inputs "bin/bindgen"))
                    (setenv "LIBCLANG_PATH"
                            (string-append (dirname (dirname clang)) "/lib"))
                    (setenv "RUSTC" (search-input-file inputs "bin/rustc"))
                    (let ((lib-src (search-input-directory
                                    inputs "lib/rustlib/src/rust/library")))
                      (setenv "RUST_LIB_SRC" lib-src)
                      ;; Prevent Rust panic source paths in Image from retaining rust/llvm store references.
                      (setenv "KRUSTFLAGS"
                              (string-append "--remap-path-prefix="
                                             (string-drop-right lib-src (string-length "/lib/rustlib/src/rust/library"))
                                             "=/rust"))))))
              (replace 'configure
                (lambda* (#:key (make-flags '()) #:allow-other-keys)
                  (setenv "EXTRAVERSION" "-asahi")
                  (let ((defconfig "arch/arm64/configs/guix_defconfig"))
                    (copy-file #$%kernel-options defconfig)
                    (chmod defconfig #o644)
                    (apply invoke "make" "guix_defconfig" make-flags)
                    (verify-config ".config" #$%kernel-options))))
              (replace 'build
                (lambda* (#:key (make-flags '()) (parallel-build? #t)
                          #:allow-other-keys)
                  (apply invoke "make"
                         `(,@(if parallel-build?
                                 (list "-j" (number->string (parallel-job-count)))
                                 '())
                           ,@make-flags
                           "Image" "modules" #$%j313-dtb))))
              (add-after 'build 'check-no-rust-reference
                (lambda _
                  (when (zero? (system* "grep" "-qaE" "/gnu/store/[0-9a-z]{32}-rust-[0-9]"
                                        "arch/arm64/boot/Image"))
                    (error "Image still names the Rust toolchain"))))
              (replace 'install
                (lambda* (#:key outputs (make-flags '()) (parallel-build? #t)
                          #:allow-other-keys)
                  (let* ((out (assoc-ref outputs "out"))
                         (builder (assoc-ref outputs "module-builder"))
                         (moddir (string-append out "/lib/modules"))
                         (dtb-src (string-append "arch/arm64/boot/dts/" #$%j313-dtb))
                         (dtb-dir (string-append out "/lib/dtbs/" (dirname #$%j313-dtb)))
                         (builder-dir (string-append builder "/lib/modules/build"))
                         (make-flags
                          (append make-flags
                                  (list "-j"
                                        (if parallel-build?
                                            (number->string (parallel-job-count))
                                            "1")))))
                    (for-each (lambda (file) (install-file file out))
                              '(".config" "arch/arm64/boot/Image"
                                "System.map" "Module.symvers"))
                    ;; make dtbs_install requires dtbs-list from the full 120-DTB build.
                    (install-file dtb-src dtb-dir)
                    (mkdir-p moddir)
                    (apply invoke "make"
                           "DEPMOD=true"
                           (string-append "MODULE_DIR=" moddir)
                           (string-append "INSTALL_PATH=" out)
                           (string-append "INSTALL_MOD_PATH=" out)
                           "INSTALL_MOD_STRIP=1"
                           "modules_install" make-flags)
                    (let* ((versions (filter (lambda (name)
                                               (not (string-prefix? "." name)))
                                             (scandir moddir)))
                           (version (match versions
                                      ((x) x))))
                      (false-if-file-not-found
                       (delete-file (string-append moddir "/" version "/build")))
                      (false-if-file-not-found
                       (delete-file (string-append moddir "/" version "/source"))))
                    (mkdir-p builder-dir)
                    (for-each (lambda (file)
                                (when (file-exists? file)
                                  (install-file file builder-dir)))
                              '("Makefile" "Kbuild" ".config"
                                "Module.symvers" "System.map"))
                    (for-each (lambda (dir)
                                (copy-recursively dir
                                                  (string-append builder-dir "/" dir)))
                              '("include" "scripts" "arch/arm64/include"))
                    (when (file-exists? "vmlinux")
                      (invoke "sh" "-c"
                              (string-append "bpftool btf dump file vmlinux format c > "
                                             builder-dir "/include/vmlinux.h")))
                    (install-file "arch/arm64/Makefile"
                                  (string-append builder-dir "/arch/arm64"))
                    (for-each (lambda (file)
                                (install-file file
                                              (string-append builder-dir "/"
                                                             (dirname file))))
                              (find-files "arch/arm64" "^module\\.lds$"))
                    ;; Dangling symlinks in kernel scripts/ fail Guix's validate-runpath.
                    (for-each
                     delete-file
                     (find-files builder-dir
                                 (lambda (file st)
                                   (and (eq? 'symlink (stat:type st))
                                        (not (false-if-exception (stat file))))))))))))))
      (native-inputs
       (modify-inputs (package-native-inputs base)
         (delete "gmp" "mpfr" "mpc")
         (replace "dwarves" dwarves/parallel)
         (prepend bpftool
                  clang-19
                  lld-19
                  rust
                  `(,rust "rust-src")
                  `(,rust "tools")
                  rust-bindgen-cli)))
      (home-page "https://asahilinux.org")
      (synopsis "Linux for Apple Silicon Macs")
      (description "The Asahi Linux kernel for Apple Silicon Macs, configured
by the standalone defconfig kernel.config."))))

;; LLVM=1 spelled out: it would also make clang and lld link the host tools, and
;; lld bypasses Guix's ld wrapper, which gives those tools their RUNPATH.
;; Clang 21 accepts -mcpu=apple-m1 (GCC 14 does not) while keeping -mgeneral-regs-only.
(define %llvm-make-flags
  '("CC=clang" "LD=ld.lld" "AR=llvm-ar" "NM=llvm-nm" "OBJCOPY=llvm-objcopy"
    "OBJDUMP=llvm-objdump" "READELF=llvm-readelf" "STRIP=llvm-strip"
    "KCFLAGS=-mcpu=apple-m1"))

(define (thinlto-kernel linux)
  "LINUX, a linux-asahi variant, built by clang 21 with ThinLTO over its C code."
  (package
    (inherit linux)
    (name (string-append (package-name linux) "-lto"))
    (arguments
     (substitute-keyword-arguments (package-arguments linux)
       ((#:make-flags flags #~'())
        #~(append (filter (lambda (f)
                            (not (or (string-prefix? "LD=" f)
                                     (string-prefix? "KCFLAGS=" f))))
                          #$flags)
                  '#$%llvm-make-flags))
       ((#:phases phases '%standard-phases)
        #~(modify-phases #$phases
            (add-after 'configure 'configure-thinlto
              (lambda* (#:key (make-flags '()) #:allow-other-keys)
                (setenv "EXTRAVERSION"
                        (string-append (getenv "EXTRAVERSION") "-lto"))
                ;; Guix's bindgen wrapper forces libclang 22; the program it
                ;; wraps heeds LIBCLANG_PATH, so C and Rust see one clang.
                (setenv "BINDGEN"
                        (string-append (dirname (getenv "BINDGEN"))
                                       "/.bindgen-real"))
                ;; RUST excludes LTO with BTF for the sake of old paholes, which
                ;; could not tell Rust's units apart in an LTO link.
                (substitute* "init/Kconfig"
                  (("PAHOLE_HAS_LANG_EXCLUDE && !LTO")
                   "PAHOLE_HAS_LANG_EXCLUDE && (!LTO || PAHOLE_VERSION >= 129)"))
                (let ((defconfig "arch/arm64/configs/guix_defconfig"))
                  (let ((port (open-file defconfig "a")))
                    (display "CONFIG_LTO_CLANG_THIN=y\n# CONFIG_LTO_NONE is not set\n"
                             port)
                    (close-port port))
                  (apply invoke "make" "guix_defconfig" make-flags)
                  (verify-config ".config" defconfig))))
            (add-after 'build 'check-no-llvm-reference
              (lambda _
                (when (zero? (system* "grep" "-qaE"
                                      "/gnu/store/[0-9a-z]{32}-(clang|lld|llvm)-[0-9]"
                                      "arch/arm64/boot/Image"))
                  (error "Image still names the LLVM toolchain"))))))))
    (native-inputs
     (modify-inputs (package-native-inputs linux)
       (replace "clang" clang-21)
       (replace "lld" lld-21)
       (prepend llvm-21)))
    (properties `((thinlto? . #t) ,@(package-properties linux)))
    (synopsis (string-append (package-synopsis linux) ", with ThinLTO"))))

(define linux-asahi-lto (thinlto-kernel linux-asahi))

(define* (lower-asahi-module name
                             #:key source inputs native-inputs outputs
                             system target
                             (linux linux-asahi)
                             (make-flags #~'())
                             #:allow-other-keys
                             #:rest arguments)
  (define private-keywords
    `(#:target #:gcc #:kmod #:linux #:inputs #:native-inputs #:make-flags
      ,@(if target '() '(#:target))))
  ;; A ThinLTO kernel's modules are bitcode until modpost, so they need its LLVM.
  (define thinlto? (assq-ref (package-properties linux) 'thinlto?))

  (bag
    (name name)
    (system system)
    (target target)
    (build-inputs `(,@(if source
                          `(("source" ,source))
                          '())
                    ,@native-inputs
                    ,@(if thinlto?
                          `(("clang" ,clang-21) ("lld" ,lld-21) ("llvm" ,llvm-21))
                          `(("lld" ,lld-19)))
                    ("perl" ,perl)
                    ("bc" ,bc)
                    ("zstd" ,zstd)
                    ,@(standard-packages)))
    (host-inputs `(,@inputs
                   ("linux" ,linux)
                   ("linux-module-builder" ,linux "module-builder")))
    (target-inputs '())
    (outputs outputs)
    (build linux-module-build)
    (arguments
     `(#:make-flags ,(if thinlto?
                         #~(append '#$%llvm-make-flags #$make-flags)
                         #~(cons* "LD=ld.lld" "KCFLAGS=-march=armv8.4-a" #$make-flags))
       ,@(strip-keyword-arguments private-keywords arguments)))))

(define asahi-module-build-system
  (build-system
    (name 'asahi-module)
    (description "Out-of-tree Linux module build using linux-asahi's module-builder output")
    (lower lower-asahi-module)))

(define %vkms-source
  (computed-file "linux-asahi-vkms-source"
                 (with-imported-modules '((guix build utils))
                   #~(begin
                       (use-modules (guix build utils))
                       (copy-recursively
                        #$(file-append %source "/drivers/gpu/drm/vkms")
                        #$output)))))

(define (make-vkms-module kernel)
  (package
    (name "linux-asahi-vkms")
    (version (package-version kernel))
    (source %vkms-source)
    (build-system asahi-module-build-system)
    (arguments
     (list #:linux kernel
           #:tests? #f
           #:make-flags #~'("CONFIG_DRM_VKMS=m")))
    (supported-systems '("aarch64-linux"))
    (home-page "https://docs.kernel.org/gpu/vkms.html")
    (synopsis "Virtual KMS driver for linux-asahi")
    (description "The @code{vkms} module: a virtual display card with atomic
planes, for testing compositors without real display hardware.")
    (license license:gpl2)))

(define linux-asahi-vkms (make-vkms-module linux-asahi))

(define %avd-source
  (computed-file "linux-asahi-avd-source"
                 (with-imported-modules '((guix build utils))
                   #~(begin
                       (use-modules (guix build utils))
                       (copy-recursively
                        #$(file-append %source
                                       "/drivers/media/platform/apple/avd")
                        #$output)))))

(define %avd-patches
  (map (lambda (name)
         (local-file
          (canonicalize-path
           (search-path %load-path
                        (string-append "engstrand/asahi/patches/apple-avd/"
                                       name)))))
       '("0001-media-apple-avd-allow-cacheable-non-coherent-MMAP-bu.patch"
         "0003-media-apple-avd-allocate-the-job-segment-table-with-.patch"
         "0005-media-apple-avd-track-job-state-so-completion-cannot-race-the-run.patch"
         "0006-media-apple-avd-hevc-read-controls-after-applying-th.patch"
         "0007-media-apple-avd-size-the-compressed-chroma-plane-for.patch"
         "0009-media-apple-avd-hevc-reject-unequal-bit-depths-and-n.patch"
         "0010-media-apple-avd-hevc-copy-the-slice-and-entry-point-.patch"
         "0011-media-apple-avd-hevc-bound-entry-points-and-complete.patch"
         "0012-media-apple-avd-free-job-tables-that-were-never-subm.patch"
         "0015-media-apple-avd-accept-HEVC-4-2-2-again-reject-forma.patch"
         "0016-media-apple-avd-h264-port-the-omarchy-fixes-to-7.3.patch")))

(define (make-avd-module kernel)
  (package
    (name "linux-asahi-avd")
    (version (package-version kernel))
    (source %avd-source)
    (build-system asahi-module-build-system)
    (arguments
     (list #:linux kernel
           #:tests? #f
           #:make-flags #~'("CONFIG_VIDEO_APPLE_AVD=m")
           #:phases
           #~(modify-phases %standard-phases
               (add-after 'unpack 'apply-patches
                 (lambda _
                   (for-each (lambda (patch)
                               (invoke "patch" "-p6" "--fuzz=0"
                                       "--no-backup-if-mismatch" "-i" patch))
                             '#$%avd-patches))))))
    (supported-systems '("aarch64-linux"))
    (home-page "https://github.com/iconidentify/omarchy-m1-video")
    (synopsis "Apple video decoder driver for linux-asahi, with fixes")
    (description "The @code{apple_avd} V4L2 stateless decoder module for the
Apple Video Decoder, with the omarchy-m1-video robustness fixes.")
    (license license:gpl2)))

(define linux-asahi-avd (make-avd-module linux-asahi))

;; Newest GravityLinux commit supporting M1-M3 (393ef80 drops them for M4+)
;; and oldest with 'Speaker Channel Map' kcontrol required by beatdropd f872eb0.
(define %gravity-linux-commit "34493f8d99450ad1d364d7110b8d07b243b533ab")

(define (gravity-sound-file name hash)
  (origin
    (method url-fetch)
    (uri (string-append "https://raw.githubusercontent.com/GravityLinux/linux/"
                        %gravity-linux-commit "/sound/soc/apple/" name))
    (file-name (string-append "gravity-linux-" name))
    (sha256 (base32 hash))))

(define %macaudio-source
  (computed-file
   "linux-asahi-macaudio-source"
   (with-imported-modules '((guix build utils))
     #~(begin
         (use-modules (guix build utils))
         (mkdir-p #$output)
         (for-each (lambda (pair)
                     (copy-file (cdr pair)
                                (string-append #$output "/" (car pair))))
                   `(("macaudio.c" . #$(gravity-sound-file "macaudio.c" "1fiq3jl5dangz1aqh517ybzl30wbmgs817wj260gzmm118ip5gxd"))
                     ("mca.c" . #$(gravity-sound-file "mca.c" "1vhf9gxqslqw89nni6xdpvn9d0f17gfhrbvm17447ykw1f8g9aq6"))
                     ("mca.h" . #$(gravity-sound-file "mca.h" "1zh8skhppv70xjdngfvhhyq1adivg3jr34sgpnpga6bg2w1w5g4a"))
                     ("speaker_safety.c" . #$(gravity-sound-file "speaker_safety.c" "1pa33f1g80fk7r0hsqg51n8iwcv0fwgwb3b7ln4zl8989s5957y9"))
                     ("speaker_safety.h" . #$(gravity-sound-file "speaker_safety.h" "01h0dfcs3aynx6pg0fhk7v014vs6mbjkdjv3bq018y503ff8ln38"))
                     ("tas2764.h" . #$(file-append %source "/sound/soc/codecs/tas2764.h"))
                     ("tas2770.h" . #$(file-append %source "/sound/soc/codecs/tas2770.h"))))
         (call-with-output-file (string-append #$output "/Makefile")
           (lambda (port)
             ;; Kbuild turns a make-line CONFIG_ into an object list, not a
             ;; macro, and the kernel's autoconf.h lacks this new symbol.
             (display "ccflags-y += -DCONFIG_SND_SOC_APPLE_SPEAKER_SAFETY_MODULE=1
snd-soc-apple-mca-y := mca.o
snd-soc-apple-speaker-safety-y := speaker_safety.o
snd-soc-macaudio-y := macaudio.o
obj-m += snd-soc-apple-mca.o snd-soc-apple-speaker-safety.o snd-soc-macaudio.o
" port)))))))

(define (make-macaudio-module kernel)
  (package
    (name "linux-asahi-macaudio")
    (version (string-append (package-version kernel) "-gravity-"
                            (string-take %gravity-linux-commit 7)))
    (source %macaudio-source)
    (build-system asahi-module-build-system)
    (arguments
     (list #:linux kernel
           #:tests? #f
           #:make-flags #~'("CONFIG_SND_SOC_APPLE_MCA=m"
                            "CONFIG_SND_SOC_APPLE_SPEAKER_SAFETY=m"
                            "CONFIG_SND_SOC_APPLE_MACAUDIO=m")
           #:phases
           #~(modify-phases %standard-phases
               (add-after 'unpack 'apply-patches
                 (lambda _
                   (for-each
                    (lambda (patch)
                      (invoke "patch" "-p1" "--fuzz=0" "--no-backup-if-mismatch"
                              "-i" patch))
                    (list #$@(map (lambda (name)
                                    (local-file
                                     (canonicalize-path
                                      (search-path
                                       %load-path
                                       (string-append "engstrand/asahi/patches/macaudio/" name)))))
                                  '("0001-macaudio-build-for-t8103-out-of-tree.patch"
                                    "0002-macaudio-route-speakers-to-secondary-under-lease-only.patch"
                                    "0003-macaudio-stop-only-speaker-fes.patch")))))))))
    (supported-systems '("aarch64-linux"))
    (home-page "https://github.com/GravityLinux/linux")
    (synopsis "GravityLinux's Apple speaker-safety sound modules for linux-asahi")
    (description "The @code{snd-soc-macaudio}, @code{snd-soc-apple-mca} and
@code{snd-soc-apple-speaker-safety} modules from GravityLinux, which lease the
speaker PCM to beatdropd and mute the amplifiers when its heartbeat stops.")
    (license license:gpl2)))

(define linux-asahi-macaudio (make-macaudio-module linux-asahi))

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
    "dm-crypt" "hid-apple" "vfat" "nls_iso8859-1"))
