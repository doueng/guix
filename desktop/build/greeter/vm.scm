;; The greeter in a throwaway VM (T370): greetd with segel's greeter on
;; virtio-gpu, user alice with password test, and root logged in on hvc0 (the
;; virtio console) for vm-test.bb to drive.  Never the live login.  The
;; watchdog is 600 s because segel draws with llvmpipe under qemu TCG.
(use-modules (gnu) (gnu system) (gnu services base) (gnu services desktop)
             (gnu services dbus) (gnu packages window-management) (gnu packages admin)
             (engstrand system greeter) (engstrand packages segel))

(operating-system
  (host-name "greetvm")
  (timezone "Europe/Stockholm")
  (locale "en_US.utf8")
  (bootloader (bootloader-configuration
               (bootloader grub-efi-bootloader)
               (targets '("/boot/efi"))))
  (kernel-arguments '("console=tty0"))
  (file-systems (cons (file-system (device (file-system-label "Guix_image")) (mount-point "/") (type "ext4"))
                      %base-file-systems))
  (users (cons (user-account (name "alice") (group "users")
                             (password (crypt "test" "$6$abc"))
                             (supplementary-groups '("video" "input")))
               %base-user-accounts))
  (packages (cons* segel sway %base-packages))
  (services
   (cons* (service segel-greeter-service-type
                   (segel-greeter-configuration (user "alice") (ready-timeout 600)))
          (service elogind-service-type)
          (service dbus-root-service-type)
          (service agetty-service-type
                   (agetty-configuration (tty "hvc0")
                                         (auto-login "root")))
          %base-services)))
