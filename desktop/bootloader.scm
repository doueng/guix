;; guix system build omits the bootloader package while reconfigure builds it.
(use-modules (gnu bootloader) (engstrand system bootloader))

(bootloader-package
 (bootloader-configuration-bootloader %familiar-bootloader-config))
