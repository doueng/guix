;; The login screen (T370): greetd on vt7 running segel's greeter mode, an
;; ivory calling card over a still from Kind Hearts and Coronets (design B;
;; design A, the Brygga card, is in docs/login-redesign.html), in place of
;; SDDM and its Xorg server.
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
  #:use-module (guix download)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module (guix records)
  #:export (segel-greeter-service-type
            segel-greeter-configuration
            %segel-greeter-service))

;; EB Garamond (SIL OFL 1.1), the card's face: a Garamond, as an Edwardian
;; calling card was engraved; SemiBold is its bold.
(define (eb-garamond weight hash)
  (origin
    (method url-fetch)
    (uri (string-append "https://raw.githubusercontent.com/octaviopardo/EBGaramond12/"
                        "106a4a6d377987459ae5e68673a4570f13b957fb/fonts/ttf/EBGaramond-"
                        weight ".ttf"))
    (file-name (string-append "EBGaramond-" weight ".ttf"))
    (sha256 (base32 hash))))

(define %garamond-regular (eb-garamond "Regular" "1f15c4809q1xqljqrx8ba3nkb3ialcv18j4k2rvb8c61sc3dqa10"))
(define %garamond-bold (eb-garamond "SemiBold" "0b6zxwy65khp77jxkpgj0k57jysszm59d8x1namp4fcq0ahjgy7b"))

;; The wallpaper: a still from Kind Hearts and Coronets (Ealing, 1949), a man
;; before the D'Ascoynes' castle, saved from FilmBooster.at's gallery for the
;; film (filmbooster.at, 161438560_e796d7.jpg).  It is likely copyrighted, so
;; it lives in the ignored local/greeter/, never in the (public) repo; without
;; it, as in a fresh clone, the greeter draws on segel's plain background.  At
;; 663x504 it is a quarter of the panel's 2560x1600, so it is made at build
;; time, once: grey, enlarged with an EWA Robidoux filter (the least ringing
;; of those tried), sharpened, a fixed fine grain so the softness reads as
;; film, cropped to 16:10 from the bottom (the lost band is canopy; the lawn
;; the card stands on is kept) and written as a baseline one-channel JPEG,
;; which segel decodes once at the panel's size, about as fast as the old
;; three-channel one.
(define %still (string-append %repo-dir "/local/greeter/kind-hearts-and-coronets.jpg"))

(define %wallpaper
  (and (file-exists? %still)
       (computed-file
        "greeter-wallpaper.jpg"
        #~(unless (zero? (system* #$(file-append imagemagick "/bin/convert")
                                  #$(local-file %still "kind-hearts-and-coronets.jpg")
                                  "-colorspace" "Gray" "-filter" "Robidoux" "-distort" "Resize" "2560x"
                                  "-unsharp" "0x2+0.7+0.02" "-seed" "1949" "-attenuate" "0.25" "+noise" "Gaussian"
                                  "-gravity" "south" "-extent" "2560x1600"
                                  "-strip" "-interlace" "none" "-quality" "90"
                                  (string-append "jpeg:" #$output)))
            (error "convert failed")))))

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
  ;; A JPEG at the panel's 2560x1600, so segel only decodes it once; #f for
  ;; none.
  (wallpaper segel-greeter-wallpaper (default %wallpaper))
  ;; After a reboot asked for from the phone (T444), log in once without a
  ;; password, into a session that locks itself first with swaylock; see
  ;; desktop/build/greeter/greetd-start.scm.  Off, the token is still used up
  ;; and the greeter shows.  Off until segel handles ext-session-lock-v1: it
  ;; offers the protocol but ignores a lock, so swaylock would lock nothing.
  (autologin? segel-greeter-autologin? (default #f)))

;; The one-shot token the root helper writes before a remote reboot, and how
;; old it may be when greetd starts.
(define %autologin-token "/var/lib/remote-reboot/autologin")
(define %autologin-max-age 900)

(define (greeter-edn config)
  ;; EDN written by Guile: a map of keywords to strings and string vectors.
  (mixed-text-file
   "segel-greeter.edn"
   "{:user \"" (segel-greeter-user config) "\"\n"
   " :layout \"English (US)\"\n"
   " :sessions-dir \"" %sessions-dir "\"\n"
   " :session-order [\"segel\" \"sway\"]\n"
   " :state-dir \"" %state-dir "\"\n"
   ;; :wallpaper nil leaves segel's plain background.
   (if (segel-greeter-wallpaper config) " :wallpaper \"" " :wallpaper nil")
   (or (segel-greeter-wallpaper config) "")
   (if (segel-greeter-wallpaper config) "\"\n" "\n")
   " :battery \"/sys/class/power_supply/macsmc-battery\"\n"
   " :wifi-command \"" network-manager "/bin/nmcli -t -f ACTIVE,SSID,SIGNAL dev wifi\"\n"
   " :poweroff [\"" elogind "/bin/loginctl\" \"poweroff\"]\n"
   " :reboot [\"" elogind "/bin/loginctl\" \"reboot\"]}\n"))

(define (greeter-launcher config)
  ;; desktop/build/greeter/segel-greeter.scm with the card's fonts and cursor;
  ;; it falls back to tuigreet when segel cannot show the card.
  (program-file
   "segel-greeter"
   #~(begin
       (setenv "SEGEL_FONT" #$%garamond-regular)
       (setenv "SEGEL_FONT_BOLD" #$%garamond-bold)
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
  ;; The greeter alone; greetd-start adds the one-shot [initial_session].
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

(define (autologin-command config)
  ;; segel's session, told to lock the screen before anything else starts
  ;; (desktop/configs/segel/init.clj).
  #~(string-append #$(file-append coreutils "/bin/env") " SEGEL_LOCK_ON_START=1 "
                   #$(file-append segel "/bin/segel-session")))

(define tailscale-ready
  ;; Exits 0 once tailscaled is up and logged in, so the session's services
  ;; (varv on :8443) answer the phone as soon as they start.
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
  ;; pam_elogind joins it from elogind-service-type, so the greeter and each
  ;; session are elogind sessions on seat0.  swaylock checks the password the
  ;; auto-login's lock is opened with.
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
          ;; tuigreet, the fallback, reads at the panel's size in Terminus 32,
          ;; as tty1-tty6 do.
          (service-extension console-font-service-type
                             (lambda (config)
                               `((,(string-append "tty" (segel-greeter-vt config))
                                  . ,(file-append font-terminus "/share/consolefonts/ter-132n")))))))
   (default-value (segel-greeter-configuration))))

(define %segel-greeter-service (service segel-greeter-service-type))
