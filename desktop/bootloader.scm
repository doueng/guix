;; The system's bootloader chain (efi-bootloader-profile: m1n1, U-Boot, dtbs).
;; guix system build leaves it out and reconfigure builds it, so prebuild
;; builds this too, or a switch compiles m1n1's rust sysroot itself (T491).
;; Imports (engstrand system bootloader) directly so building it never
;; evaluates Home features or checkouts.lock.
(use-modules (gnu bootloader) (engstrand system bootloader))

(bootloader-package
 (bootloader-configuration-bootloader %familiar-bootloader-config))
