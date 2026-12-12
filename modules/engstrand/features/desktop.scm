(define-module (engstrand features desktop)
  #:use-module (engstrand asahi home-sound)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (engstrand packages bluetui)
  #:use-module (engstrand packages eko)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages ghostty)
  #:use-module (engstrand packages hex)
  #:use-module (engstrand packages segel)
  #:use-module (engstrand packages slurp)
  #:use-module (gnu home services)
  #:use-module (gnu home services desktop)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu home services xdg)
  #:use-module (gnu packages)
  #:use-module (gnu packages glib)
  #:use-module (guix gexp)
  #:use-module (gnu services)
  #:use-module (gnu services desktop)
  #:export (feature-familiar-desktop))

(define %desktop-home-packages
  (append (list bluetui
                ;; eko replaces Hex for dictation (T446); Hex stays installed
                ;; until eko reaches parity.
                eko
                hex
                ghostty)
          (map specification->package
               '("imv"
                 "xdg-utils"
                 "xdg-desktop-portal"
                 "xdg-desktop-portal-gtk"
                 ;; Screen sharing under segel, which serves wlr-screencopy.
                 "xdg-desktop-portal-wlr"
                 "wlr-randr"
                 "wl-clipboard"
                 "cliphist"
                 "wtype"))))

(define %desktop-system-packages
  ;; slurp, Cmd+Shift+I's region picker, with no box until a drag (T375).
  (cons* segel
         slurp/quiet-hover
         (map specification->package
             '("bluez"
               ;; The fallback session, for when segel will not run (T341):
               ;; the greeter offers it beside segel; desktop/configs/sway/config.
               "sway"
               "polkit-gnome"
               "grim"
               "libnotify"
               ;; Fonts go in the system profile: flatpak Chrome sees only these.
               "font-dejavu"
               "font-jetbrains-mono"
               "font-google-noto-emoji"
               "adwaita-icon-theme"))))

;; Full path: reconfigure evaluates this as root, so $HOME would not be the user's.
;; Hand-written because xdg-desktop-entry would spell MimeType as Mimetype.
(define %oilfm-desktop-file
  (plain-file "oilfm.desktop"
              "[Desktop Entry]
Type=Application
Name=oilfm
GenericName=File Manager
Comment=Edit a directory as text, then apply the changes
Exec=/home/engstrand/.local/bin/oilfm %U
Icon=folder
Terminal=false
Categories=System;FileTools;FileManager;
MimeType=inode/directory;
StartupWMClass=oilfm
"))

(define %view-desktop-file
  (plain-file "view.desktop"
              "[Desktop Entry]
Type=Application
Name=Markdown Viewer
Comment=Render markdown and open it in Chrome with live reload
Exec=/home/engstrand/.local/bin/view %U
Icon=text-x-generic
Terminal=false
NoDisplay=true
Categories=Utility;
MimeType=text/markdown;text/x-markdown;
"))

(define %home-desktop-entries
  (simple-service 'familiar-desktop-entries home-xdg-data-files-service-type
                  `(("applications/oilfm.desktop" ,%oilfm-desktop-file)
                    ("applications/view.desktop" ,%view-desktop-file))))

(define %home-mime-service
  (service home-xdg-mime-applications-service-type
    (home-xdg-mime-applications-configuration
      (default '(("x-scheme-handler/http" . "com.google.Chrome.desktop")
                 ("x-scheme-handler/https" . "com.google.Chrome.desktop")
                 ("text/html" . "com.google.Chrome.desktop")
                 ("inode/directory" . "oilfm.desktop")
                 ("text/markdown" . "view.desktop")
                 ("text/x-markdown" . "view.desktop")
                 ("image/jpeg" . "imv.desktop")
                 ("image/png" . "imv.desktop")
                 ("image/webp" . "imv.desktop"))))))

(define %home-user-dirs-service
  (service home-xdg-user-directories-service-type
    (home-xdg-user-directories-configuration
      (documents "$HOME")
      (music "$HOME")
      (projects "$HOME")
      (publicshare "$HOME")
      (templates "$HOME")
      (videos "$HOME"))))

(define %clipboard-history-service
  (simple-service 'familiar-clipboard-history home-shepherd-service-type
    (list (home-forkexec-service
           'clipboard-history
           '("~/.local/bin/clipboard-history" "watch")
           "Record the Wayland clipboard history with cliphist."
           #:respawn-delay 5))))

;; TODO(T315): works around a previous login's dbus-daemon deleting the new
;; bus socket (T311). elogind linger (Guix bug 76998, PR 12720) makes it
;; unnecessary; see docs/shepherd-multi-login.html, then remove this type,
;; session-bus.scm and session-bus-test.bb, and use home-dbus-service-type.
;; Guix's home-dbus-service-type, except that start first kills a previous
;; login's dbus-daemon on the same socket. At a quick re-login the old Home
;; Shepherd stopped its bus after the new one had started, and the old daemon
;; deleted the shared socket file on exit: the new bus ran unreachable, and
;; flatpak Chrome would not start from the launcher (T311). The procedure is
;; desktop/build/home/session-bus.scm, tested by session-bus-test.bb there.
(define (home-session-dbus-shepherd-services _)
  (list (shepherd-service
         (documentation "Run the session D-Bus daemon, after killing a previous login's on its socket.")
         (provision '(dbus))
         (modules '((shepherd support)))
         (start #~(let ((clear-stale-buses!
                         (primitive-load #$(package-asset "desktop/build/home/session-bus.scm")))
                        (socket (string-append (or (getenv "XDG_RUNTIME_DIR")
                                                   (format #f "/run/user/~a" (getuid)))
                                               "/bus")))
                    (lambda args
                      (clear-stale-buses! socket)
                      (apply (make-forkexec-constructor
                              (list #$(file-append dbus "/bin/dbus-daemon")
                                    "--nofork" "--session"
                                    (string-append "--address=unix:path=" socket))
                              #:environment-variables
                              (cons "DBUS_VERBOSE=1" (default-environment-variables))
                              #:log-file (string-append %user-log-dir "/dbus.log"))
                             args))))
         (stop #~(make-kill-destructor)))))

(define home-session-dbus-service-type
  (service-type
   (name 'home-session-dbus)
   (extensions
    (list (service-extension home-shepherd-service-type
                             home-session-dbus-shepherd-services)
          (service-extension home-environment-variables-service-type
                             (const '(("DBUS_SESSION_BUS_ADDRESS"
                                       . "unix:path=${XDG_RUNTIME_DIR:-/run/user/$UID}/bus"))))))
   (default-value #f)
   (description "Run the session D-Bus daemon, safe across a quick re-login.")))

;; TODO(T315): a canary for a quick re-login's lost audio sockets (T312). Under
;; elogind linger (Guix bug 76998, PR 12720) it runs once per boot; see
;; docs/shepherd-multi-login.html, then remove after a quiet week.
;; After each login, check that the session has sound and notify when it has
;; not: the audio services run, their sockets answer and a default sink exists
;; (T312). The check runs in the background, so the one-shot never holds up
;; the login; its output goes to ~/.local/state/audio-check.log.
(define %audio-check-service
  (simple-service 'familiar-audio-check home-shepherd-service-type
    (list (shepherd-service
           (provision '(audio-check))
           (requirement '(pipewire wireplumber pipewire-pulseaudio))
           (documentation "Check after login that the session has sound.")
           (one-shot? #t)
           (start #~(lambda _
                      (let ((home (getenv "HOME")))
                        (fork+exec-command
                         (list (string-append home "/.local/bin/audio-check")
                               "--wait" "60" "--notify")
                         #:log-file (string-append home "/.local/state/audio-check.log")))
                      #t))))))

;; Chrome's sandbox fontconfig rejects the system profile's web fonts
;; (docs/fonts.html). A copy, not a link: the sandbox cannot see the store.
(define %chrome-fontconfig-service
  (simple-service 'familiar-chrome-fontconfig home-activation-service-type
    #~(let* ((dir (string-append (getenv "HOME")
                                 "/.var/app/com.google.Chrome/config/fontconfig"))
             (file (string-append dir "/fonts.conf")))
        (for-each (lambda (d) (unless (file-exists? d) (mkdir d)))
                  (let loop ((d dir) (acc '()))
                    (if (or (string=? d "/") (file-exists? d))
                        acc
                        (loop (dirname d) (cons d acc)))))
        (when (file-exists? file) (delete-file file))
        (copy-file #$(package-asset "desktop/build/home/chrome-fonts.conf") file)
        (chmod file #o644))))

(define (feature-familiar-desktop)
  (feature-package-set
   'familiar-desktop
   #:home-packages %desktop-home-packages
   #:system-packages %desktop-system-packages
   #:system-services (list (service bluetooth-service-type
                                    (bluetooth-configuration (auto-enable? #t))))
   #:home-services (list (service home-session-dbus-service-type)
                         (service home-pipewire-service-type
                                  (home-pipewire-configuration
                                   (pipewire-debug "W")
                                   (wireplumber-debug "W")))
                         %home-mime-service
                         %home-desktop-entries
                         %home-user-dirs-service
                         %clipboard-history-service
                         %audio-check-service
                         %chrome-fontconfig-service)))
