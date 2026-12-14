;; The system's bootloader chain (efi-bootloader-profile: m1n1, U-Boot, dtbs).
;; guix system build leaves it out and reconfigure builds it, so prebuild
;; builds this too, or a switch compiles m1n1's rust sysroot itself (T491).
(use-modules (gnu bootloader) (gnu system) (engstrand config))

(bootloader-package
 (bootloader-configuration-bootloader (operating-system-bootloader %familiar-os)))
