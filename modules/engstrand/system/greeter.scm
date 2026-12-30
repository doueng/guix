;; Avoids Guix's greetd-service-type, which adds pam_mount over /run/user/UID
;; and hides elogind's lingered runtime directory and Home Shepherd socket.
(define-module (engstrand system greeter)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages segel)
  #:use-module (engstrand packages tailscale)
  #:use-module (gnu packages admin)
  #:use-module (gnu packages base)
  #:use-module (gnu packages fonts)
  #:use-module (gnu packages freedesktop)
  #:use-module (gnu packages gnome)
  #:use-module (gnu packages guile)
  #:use-module (gnu packages imagemagick)
  #:use-module (gnu packages window-management)
  #:use-module (gnu services)
  #:use-module (gnu services base)
  #:use-module (gnu services shepherd)
  #:use-module (gnu system pam)
  #:use-module (gnu system shadow)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module (guix records)
  #:export (segel-greeter-service-type
            segel-greeter-configuration
            %segel-greeter-service))

(define (jetbrains-mono weight)
  (file-append font-jetbrains-mono "/share/fonts/truetype/JetBrainsMono-" weight ".ttf"))

(define %wallpaper
  (computed-file
   "greeter-wallpaper.jpg"
   #~(unless (zero? (system* #$(file-append imagemagick "/bin/convert")
                             #$(package-asset "desktop/configs/segel/wallpaper.jpg")
                             "-filter" "Lanczos" "-resize" "2560x1600^"
                             "-gravity" "center" "-extent" "2560x1600"
                             "-strip" "-interlace" "none" "-quality" "90"
                             (string-append "jpeg:" #$output)))
       (error "convert failed"))))

(define %tokens (package-asset "desktop/configs/design/tokens.edn"))

(define %state-dir "/var/lib/segel-greeter")
(define %sessions-dir "/run/current-system/profile/share/wayland-sessions")

(define-record-type* <segel-greeter-configuration>
  segel-greeter-configuration make-segel-greeter-configuration
  segel-greeter-configuration?
  (user segel-greeter-user (default "engstrand"))
  (vt segel-greeter-vt (default "7"))
  (ready-timeout segel-greeter-ready-timeout (default 15))
  (wallpaper segel-greeter-wallpaper (default %wallpaper))
  (autologin? segel-greeter-autologin? (default #t)))

(define %autologin-token "/var/lib/remote-reboot/autologin")
(define %autologin-max-age 900)
(define %login-token "/var/lib/remote-reboot/login")
(define %login-max-age 60)

(define (greeter-edn config)
  (mixed-text-file
   "segel-greeter.edn"
   "{:user \"" (segel-greeter-user config) "\"\n"
   " :layout \"English (US)\"\n"
   " :sessions-dir \"" %sessions-dir "\"\n"
   " :session-order [\"segel\" \"sway\"]\n"
   " :state-dir \"" %state-dir "\"\n"
   (if (segel-greeter-wallpaper config) " :wallpaper \"" " :wallpaper nil")
   (or (segel-greeter-wallpaper config) "")
   (if (segel-greeter-wallpaper config) "\"\n" "\n")
   " :tokens \"" %tokens "\"\n"
   " :battery \"/sys/class/power_supply/macsmc-battery\"\n"
   " :wifi-command \"" network-manager "/bin/nmcli -t -f ACTIVE,SSID,SIGNAL dev wifi\"\n"
   " :poweroff [\"" elogind "/bin/loginctl\" \"poweroff\"]\n"
   " :reboot [\"" elogind "/bin/loginctl\" \"reboot\"]}\n"))

(define (greeter-launcher config)
  (program-file
   "segel-greeter"
   #~(begin
       (setenv "SEGEL_FONT" #$(jetbrains-mono "Regular"))
       (setenv "SEGEL_FONT_BOLD" #$(jetbrains-mono "Bold"))
       (setenv "XCURSOR_PATH" "/run/current-system/profile/share/icons")
       (setenv "XCURSOR_THEME" "Adwaita")
       ;; Mesa's shader cache; the greeter's home is /var/empty.
       (setenv "XDG_CACHE_HOME" #$(string-append %state-dir "/cache"))
       (execl #$(file-append guile-3.0 "/bin/guile") "guile" "--no-auto-compile"
              #$(package-asset "desktop/build/greeter/segel-greeter.scm")
              #$(string-append %state-dir "/greeter.log")
              #$(number->string (segel-greeter-ready-timeout config))
              #$(file-append segel "/bin/segel") #$(greeter-edn config)
              "--" #$(file-append tuigreet "/bin/tuigreet")
              "--time" "--asterisks" "--sessions" #$%sessions-dir
              "--greeting" "segel's greeter did not start: text login"
              "--cmd" #$(file-append segel "/bin/segel-session")))
   #:guile guile-3.0))

(define (greetd-config config)
  (mixed-text-file
   "greetd.toml"
   "[terminal]\n"
   "vt = " (segel-greeter-vt config) "\n"
   "switch = true\n"
   "[general]\n"
   "source_profile = true\n"
   "[default_session]\n"
   "user = \"greeter\"\n"
   "command = \"" (greeter-launcher config) "\"\n"))

(define (autologin-command config)
  #~(string-append #$(file-append coreutils "/bin/env") " SEGEL_LOCK_ON_START=1 "
                   #$(file-append segel "/bin/segel-session")))

(define tailscale-ready
  (program-file
   "tailscale-ready"
   #~(exit (zero? (system (string-append #$(file-append coreutils "/bin/timeout") " 5 "
                                         #$(file-append tailscale "/bin/tailscale")
                                         " status --peers=false >/dev/null 2>&1"))))
   #:guile guile-3.0))

(define (greeter-accounts config)
  (list (user-group (name "greeter") (system? #t))
        (user-account
         (name "greeter")
         (group "greeter")
         (system? #t)
         (comment "segel's login screen")
         (home-directory "/var/empty")
         (create-home-directory? #f)
         (shell (file-append shadow "/sbin/nologin")))))

(define (greeter-pam config)
  (cons (unix-pam-service "greetd" #:login-uid? #t)
        (if (segel-greeter-autologin? config) (list (unix-pam-service "swaylock")) '())))

(define (greeter-activation config)
  #~(begin
      (use-modules (guix build utils))
      (let ((dir #$%state-dir)
            (user (getpwnam "greeter")))
        (for-each (lambda (d)
                    (mkdir-p d)
                    (chown d (passwd:uid user) (passwd:gid user)))
                  (list dir (string-append dir "/cache")))
        (chmod dir #o750))))

(define (greeter-shepherd config)
  (list (shepherd-service
         (documentation "greetd with segel's greeter (T370).")
         (provision (list (symbol-append 'term-tty (string->symbol (segel-greeter-vt config)))
                          'greetd))
         (requirement '(pam user-processes host-name udev virtual-terminal elogind))
         (start #~(make-forkexec-constructor
                   (list #$(file-append guile-3.0 "/bin/guile") "--no-auto-compile"
                         #$(package-asset "desktop/build/greeter/greetd-start.scm")
                         "--base" #$(greetd-config config)
                         "--out" "/run/greetd.toml"
                         "--token" #$%autologin-token
                         "--max-age" #$(number->string %autologin-max-age)
                         "--login-token" #$%login-token
                         "--login-max-age" #$(number->string %login-max-age)
                         "--autologin" #$(if (segel-greeter-autologin? config) "on" "off")
                         "--user" #$(segel-greeter-user config)
                         "--command" #$(autologin-command config)
                         "--ready-command" #$tailscale-ready
                         "--" #$(file-append greetd "/sbin/greetd"))
                   #:log-file "/var/log/greetd.log"))
         (stop #~(make-kill-destructor))
         (respawn? #t))))

(define segel-greeter-service-type
  (service-type
   (name 'segel-greeter)
   (description "greetd on a VT with segel's greeter, tuigreet when segel fails.")
   (extensions
    (list (service-extension account-service-type greeter-accounts)
          (service-extension pam-root-service-type greeter-pam)
          (service-extension activation-service-type greeter-activation)
          (service-extension shepherd-root-service-type greeter-shepherd)
          (service-extension profile-service-type
                             (lambda (config) (if (segel-greeter-autologin? config) (list swaylock) '())))
          (service-extension console-font-service-type
                             (lambda (config)
                               `((,(string-append "tty" (segel-greeter-vt config))
                                  . ,(file-append font-terminus "/share/consolefonts/ter-132n")))))))
   (default-value (segel-greeter-configuration))))

(define %segel-greeter-service (service segel-greeter-service-type))
