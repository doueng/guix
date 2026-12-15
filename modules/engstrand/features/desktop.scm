(define-module (engstrand features desktop)
  #:use-module (engstrand asahi beatdrop)
  #:use-module (engstrand asahi home-sound)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (engstrand packages ane-d)
  #:use-module (engstrand packages bluetui)
  #:use-module (engstrand packages eko)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages ghostty)
  #:use-module (engstrand packages segel)
  #:use-module (engstrand packages slurp)
  #:use-module (gnu home services)
  #:use-module (gnu home services desktop)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu home services xdg)
  #:use-module (gnu packages)
  #:use-module (guix gexp)
  #:use-module (gnu services)
  #:use-module (gnu services desktop)
  #:export (feature-familiar-desktop))

(define %desktop-home-packages
  (append (list bluetui
                ;; eko: push-to-talk dictation behind SUPER+M (T446).
                eko
                ;; ane-d on PATH too: ane-d status, and eko's check.sh.
                ane-d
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

;; ane-d (T459): eko's encoder on the M1 Neural Engine. eko asks it to load
;; at the key press and uses the CPU when it is down or not yet loaded, so
;; this service only makes dictation faster. It needs /dev/accel/accel0 (the
;; ane module; the video group, config.scm); without it ane-d exits and the
;; respawn limit stops it. The model pins 1169 MiB until 60 s unused.
(define %ane-d-service
  (simple-service 'familiar-ane-d home-shepherd-service-type
    (list (home-forkexec-service
           'ane-d
           (list (file-append ane-d "/bin/ane-d") "serve")
           "Serve the M1 Neural Engine to eko (ane-d)."
           #:respawn-delay 5))))

(define %clipboard-history-service
  (simple-service 'familiar-clipboard-history home-shepherd-service-type
    (list (home-forkexec-service
           'clipboard-history
           '("~/.local/bin/clipboard-history" "watch")
           "Record the Wayland clipboard history with cliphist."
           #:respawn-delay 5))))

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
   #:home-services (append
                    (list (service home-dbus-service-type)
                          (service home-pipewire-service-type
                                   (home-pipewire-configuration
                                    (pipewire-debug "W")
                                    (wireplumber-debug "W")))
                          %home-mime-service
                          %home-desktop-entries
                          %home-user-dirs-service
                          %clipboard-history-service
                          %ane-d-service
                          %chrome-fontconfig-service)
                    ;; The speaker sink in front of beatdropd (T492).
                    (if (beatdrop?)
                        (list (service home-beatdropd-pw-service-type))
                        '()))))
