;; The login screen (T370): greetd on vt7 running segel's greeter mode, the
;; Brygga card (docs/login-redesign.html, design A), in place of SDDM and its
;; Xorg server.
;;
;; This is greetd without Guix's greetd-service-type, which also puts
;; pam_mount on greetd's and login's PAM stacks to mount a fresh tmpfs on
;; /run/user/UID at each login and unmount it at logout.  elogind already
;; makes that directory, and T315's linger keeps it for the whole boot; a
;; second tmpfs over it would hide the Home Shepherd's socket from the next
;; login (T311).  So: a greeter account, the greetd PAM service, a config file
;; and the Shepherd service, nothing else.
;;
;; No lockout: the launcher (desktop/build/greeter/segel-greeter.scm) waits
;; 15 s for segel to say it is ready, and if segel fails to start, hangs
;; before its first frame or exits non-zero, this round of the greeter is
;; tuigreet on the same VT instead.
;; tty1-tty6 keep their text logins (Ctrl+Alt+F1..F6, the card says so).
(define-module (engstrand system greeter)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages segel)
  #:use-module (gnu packages admin)
  #:use-module (gnu packages fonts)
  #:use-module (gnu packages freedesktop)
  #:use-module (gnu packages gnome)
  #:use-module (gnu packages guile)
  #:use-module (gnu services)
  #:use-module (gnu services base)
  #:use-module (gnu services shepherd)
  #:use-module (gnu system pam)
  #:use-module (gnu system shadow)
  #:use-module (guix download)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module (guix records)
  #:export (segel-greeter-service-type
            segel-greeter-configuration
            %segel-greeter-service))

;; Alegreya 2.008 (SIL OFL 1.1), the card's face as on the personal site.
(define (alegreya weight hash)
  (origin
    (method url-fetch)
    (uri (string-append "https://raw.githubusercontent.com/huertatipografica/Alegreya/v2.008/fonts/ttf/Alegreya-"
                        weight ".ttf"))
    (file-name (string-append "Alegreya-" weight ".ttf"))
    (sha256 (base32 hash))))

(define %alegreya-regular (alegreya "Regular" "0dk0i82l80n4dm6sx8qwvd4ngw7xgm9q3v6x30d0rnnirwgvqr8h"))
(define %alegreya-bold (alegreya "Bold" "110ndnc4f0gqdm3lyffbw6wffi7mm93agz9g8iwshxvndh17qpxs"))

(define %state-dir "/var/lib/segel-greeter")
(define %sessions-dir "/run/current-system/profile/share/wayland-sessions")

(define-record-type* <segel-greeter-configuration>
  segel-greeter-configuration make-segel-greeter-configuration
  segel-greeter-configuration?
  (user segel-greeter-user (default "engstrand"))        ; prefilled on the card
  (vt segel-greeter-vt (default "7"))
  ;; Seconds segel may take to draw its first frame before tuigreet runs
  ;; instead; it takes about 0.1 s on the panel.
  (ready-timeout segel-greeter-ready-timeout (default 15))
  ;; Pre-scaled to the panel's 2560x1600, so segel only decodes it once.
  (wallpaper segel-greeter-wallpaper
             (default (package-asset "desktop/build/greeter/brygga.jpg"))))

(define (greeter-edn config)
  ;; EDN written by Guile: a map of keywords to strings and string vectors.
  (mixed-text-file
   "segel-greeter.edn"
   "{:user \"" (segel-greeter-user config) "\"\n"
   " :layout \"English (US)\"\n"
   " :sessions-dir \"" %sessions-dir "\"\n"
   " :session-order [\"segel\" \"sway\"]\n"
   " :state-dir \"" %state-dir "\"\n"
   " :wallpaper \"" (segel-greeter-wallpaper config) "\"\n"
   " :battery \"/sys/class/power_supply/macsmc-battery\"\n"
   " :wifi-command \"" network-manager "/bin/nmcli -t -f ACTIVE,SSID,SIGNAL dev wifi\"\n"
   " :poweroff [\"" elogind "/bin/loginctl\" \"poweroff\"]\n"
   " :reboot [\"" elogind "/bin/loginctl\" \"reboot\"]}\n"))

(define (greeter-launcher config)
  ;; desktop/build/greeter/segel-greeter.scm with the Brygga fonts and cursor;
  ;; it falls back to tuigreet when segel cannot show the card.
  (program-file
   "segel-greeter"
   #~(begin
       (setenv "SEGEL_FONT" #$%alegreya-regular)
       (setenv "SEGEL_FONT_BOLD" #$%alegreya-bold)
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
   ;; Show vt7 at boot, as SDDM did.
   "switch = true\n"
   "[general]\n"
   "source_profile = true\n"
   "[default_session]\n"
   "user = \"greeter\"\n"
   "command = \"" (greeter-launcher config) "\"\n"))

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
  ;; pam_elogind joins it from elogind-service-type, so the greeter and each
  ;; session are elogind sessions on seat0.
  (list (unix-pam-service "greetd" #:login-uid? #t)))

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
                   (list #$(file-append greetd "/sbin/greetd") "-c" #$(greetd-config config))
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
          ;; tuigreet, the fallback, reads at the panel's size in Terminus 32,
          ;; as tty1-tty6 do.
          (service-extension console-font-service-type
                             (lambda (config)
                               `((,(string-append "tty" (segel-greeter-vt config))
                                  . ,(file-append font-terminus "/share/consolefonts/ter-132n")))))))
   (default-value (segel-greeter-configuration))))

(define %segel-greeter-service (service segel-greeter-service-type))
