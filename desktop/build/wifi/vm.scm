(use-modules (gnu) (guix gexp) (gnu bootloader u-boot) (gnu services dbus) (gnu services desktop)
             (gnu services networking) (gnu services shepherd)
             (gnu packages admin) (gnu packages bash) (gnu packages curl)
             (gnu packages dns) (gnu packages gnome) (gnu packages linux)
             (gnu packages networking) (gnu packages polkit)
             (engstrand packages snabb))

(define (repo-script name . args)
  (program-file (string-append "run-" name)
    #~(begin
        (let ((log (open-file #$(string-append "/tmp/" name ".log") "a0")))
          (dup2 (fileno log) 1)
          (dup2 (fileno log) 2))
        (setenv "PATH" "/run/privileged/bin:/run/current-system/profile/bin:/run/current-system/profile/sbin")
        (execl #$(file-append snabb-bb "/bin/snabb") "snabb"
               #$(string-append "/repo/desktop/build/wifi/" name) #$@args))))

(define access-points
  (simple-service 'access-points shepherd-root-service-type
    (list (shepherd-service
           (provision '(access-points))
           (requirement '(udev user-processes))
           (one-shot? #t)
           (start #~(lambda _ (zero? (system* #$(repo-script "vm-aps.bb")))))))))

(operating-system
  (host-name "wifivm")
  (timezone "Europe/Stockholm")
  (locale "en_US.utf8")
  (bootloader (bootloader-configuration
               (bootloader u-boot-bootloader)
               (targets '("/dev/vda"))))
  (kernel-arguments '("console=ttyAMA0"))
  (file-systems (cons (file-system (device "/dev/vda1") (mount-point "/") (type "ext4"))
                      %base-file-systems))
  (users (cons (user-account (name "alice") (group "users")
                             (supplementary-groups '("netdev"))
                             (shell (repo-script "vm-client.bb")))
               %base-user-accounts))
  (packages (cons* snabb-bb curl dnsmasq hostapd iproute iw kmod network-manager %base-packages))
  (services
   (cons* access-points
          (service elogind-service-type)
          (service dbus-root-service-type)
          (service polkit-service-type)
          (service iwd-service-type
                   (iwd-configuration (shepherd-requirement '(access-points))))
          (service network-manager-service-type
                   (network-manager-configuration
                    (shepherd-requirement '(iwd))
                    (dns "dnsmasq")))
          (modify-services %base-services
            (mingetty-service-type config =>
              (if (string=? (mingetty-configuration-tty config) "tty1")
                  (mingetty-configuration (inherit config) (auto-login "alice"))
                  config))))))
