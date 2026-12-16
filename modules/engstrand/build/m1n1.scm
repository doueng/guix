;; Copied from the asahi-guix channel (https://codeberg.org/asahi-guix/channel,
;; b9132769, modules/asahi/guix/build/bootloader/m1n1.scm), GPL-3.0-or-later.
(define-module (engstrand build m1n1)
  #:use-module (gnu build image)
  #:use-module (guix build utils)
  #:use-module (ice-9 popen)
  #:use-module (ice-9 binary-ports)
  #:use-module (srfi srfi-1)
  #:export (install-m1n1-u-boot-grub
            m1n1-initialize-efi-partition))

(define (append-file-to-port path out)
  (call-with-input-file path
    (lambda (in)
      (dump-port in out))
    #:binary #t))

(define* (write-m1n1 m1n1 target #:key dtbs u-boot)
  (unless (file-exists? m1n1)
    (error "m1n1 binary missing:" m1n1))
  (unless (and (pair? dtbs) (every file-exists? dtbs))
    (error "m1n1 DTBs missing:" dtbs))
  (unless (and u-boot (file-exists? u-boot))
    (error "m1n1 U-Boot payload missing:" u-boot))
  (mkdir-p (dirname target))
  (call-with-output-file target
    (lambda (out)
      (append-file-to-port m1n1 out)
      (for-each (lambda (dtb) (append-file-to-port dtb out)) dtbs)
      (let ((gz (open-pipe* OPEN_READ "gzip" "-c" u-boot)))
        (dump-port gz out)
        (unless (zero? (status:exit-val (close-pipe gz)))
          (error "gzip failed compressing u-boot:" u-boot)))
      (force-output out)
      (false-if-exception (fsync out)))
    #:binary #t))

(define* (update-m1n1 m1n1 target #:key dtbs u-boot)
  (let ((new-file (string-append target ".new"))
        (old-file (string-append target ".old")))
    (write-m1n1 m1n1 new-file #:dtbs dtbs #:u-boot u-boot)
    ;; Copy backup before atomic rename so boot.bin has no power-loss window.
    (when (file-exists? target)
      (copy-file target old-file))
    (rename-file new-file target)))

(define* (install-bootloader-to-esp bootloader esp)
  (format #t "Installing m1n1 to ~a ...\n" esp)
  (let* ((install-dir (string-append esp "/m1n1"))
         (target-bin (string-append install-dir "/boot.bin"))
         (dtbs (find-files (string-append bootloader "/lib/dtbs") "\\.dtb$"
                           #:stat stat #:directories? #f))
         (m1n1 (string-append bootloader "/libexec/m1n1.bin"))
         (u-boot (string-append bootloader "/libexec/u-boot-nodtb.bin")))
    (update-m1n1 m1n1 target-bin #:dtbs dtbs #:u-boot u-boot)))

(define (install-grub-efi-removable bootloader efi-dir mount-point)
  (when efi-dir
    (let ((grub-install (string-append bootloader "/sbin/grub-install"))
          (install-dir (string-append mount-point "/boot"))
          (target-esp (if (file-exists? (string-append mount-point efi-dir))
                          (string-append mount-point efi-dir)
                          efi-dir)))
      (setenv "GRUB_ENABLE_CRYPTODISK" "y")
      (invoke/quiet grub-install "--boot-directory" install-dir
                    "--removable"
                    "--bootloader-id=Guix"
                    "--efi-directory" target-esp))))

(define (install-m1n1-u-boot bootloader efi-dir mount-point)
  (when efi-dir
    (let* ((target-esp (if (file-exists? (string-append mount-point efi-dir))
                           (string-append mount-point efi-dir)
                           efi-dir)))
      (install-bootloader-to-esp bootloader target-esp))))

(define (install-m1n1-u-boot-grub bootloader efi-dir mount-point)
  (install-m1n1-u-boot bootloader efi-dir mount-point)
  (install-grub-efi-removable bootloader efi-dir mount-point))

(define* (m1n1-initialize-efi-partition
          root
          #:key bootloader-package grub-efi
          #:allow-other-keys)
  (initialize-efi-partition root #:grub-efi grub-efi)
  (install-bootloader-to-esp bootloader-package root))
