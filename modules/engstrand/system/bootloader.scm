(define-module (engstrand system bootloader)
  #:use-module (engstrand asahi boot)
  #:use-module (engstrand asahi kernel)
  #:use-module (engstrand asahi services)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages omarchy-ane)
  #:use-module (gnu bootloader)
  #:use-module (gnu bootloader grub)
  #:use-module (gnu system keyboard)
  #:use-module (gnu packages base)
  #:use-module (gnu packages bash)
  #:use-module (gnu packages compression)
  #:use-module (gnu packages guile)
  #:use-module (gnu packages linux)
  #:use-module (guix gexp)
  #:use-module (guix modules)
  #:use-module (guix packages))

(define-public linux-asahi-ane (omarchy-ane-module linux-asahi))

(define-public asahi-dtbs-ane (dtbs-with-ane linux-asahi))

(define-public asahi-u-boot-os-prepare
  (package
    (inherit asahi-u-boot)
    (name "asahi-u-boot-os-prepare")
    (source
     (origin
       (inherit (package-source asahi-u-boot))
       (patches
        (append (origin-patches (package-source asahi-u-boot))
                (list (package-asset "modules/engstrand/system/u-boot-xhci-dwc3-os-prepare.patch"))))))))

(define m1n1-u-boot-grub-installer
  (with-extensions (list coreutils bash-minimal gzip guile-sqlite3)
    (with-imported-modules (source-module-closure
                            '((engstrand build m1n1))
                            #:select? import-build-module?)
      #~(lambda (bootloader efi-dir mount-point)
          (use-modules (engstrand build m1n1))
          (setenv "PATH" (string-join
                          (filter string?
                                  (list (getenv "PATH")
                                        (string-append #$bash-minimal "/bin")
                                        (string-append #$coreutils "/bin")
                                        (string-append #$gzip "/bin")))
                          ":"))
          (install-m1n1-u-boot-grub bootloader efi-dir mount-point)))))

(define-public m1n1-u-boot-grub-bootloader-os-prepare
  (efi-bootloader-chain
   grub-efi-removable-bootloader
   #:installer m1n1-u-boot-grub-installer
   #:packages (list asahi-dtbs-ane asahi-m1n1 asahi-u-boot-os-prepare)))

(define %grub-keyboard-layout
  (keyboard-layout "us" #:options '("caps:ctrl_modifier" "terminate:ctrl_alt_bksp")))

;; Shared by system/asahi.scm, desktop/bootloader.scm and desktop/gc-generations.scm,
;; so gc and bootloader builds need not evaluate Home features or checkouts.lock.
(define-public %familiar-bootloader-config
  (bootloader-configuration
   (bootloader m1n1-u-boot-grub-bootloader-os-prepare)
   (targets '("/boot/efi"))
   (keyboard-layout %grub-keyboard-layout)))
