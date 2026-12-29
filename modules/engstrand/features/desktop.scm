(define-module (engstrand features desktop)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages fonts)
  #:use-module (engstrand packages segel)
  #:use-module (engstrand packages spejare)
  #:use-module (gnu home services)
  #:use-module (gnu home services desktop)
  #:use-module (gnu home services fontutils)
  #:use-module (gnu home services xdg)
  #:use-module (gnu packages)
  #:use-module (guix gexp)
  #:use-module (gnu services)
  #:use-module (gnu services desktop)
  #:use-module (sxml simple)
  #:export (feature-familiar-desktop))

(define %desktop-home-packages
  (cons spejare-gate
        (map specification->package
             '("foot"
               "xdg-utils"
               "xdg-desktop-portal"
               "xdg-desktop-portal-gtk"
               "xdg-desktop-portal-wlr"
               "wlr-randr"
               "wl-clipboard"))))

(define %desktop-system-packages
  (cons segel
        ;; Fonts go in the system profile: flatpak Chrome sees only these.
        (append %desktop-fonts
                (map specification->package
                     '("bluez"
                       "sway"
                       "polkit-gnome"
                       "tesseract-ocr"
                       "libnotify"
                       "adwaita-icon-theme")))))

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

(define %imgview-desktop-file
  (plain-file "imgview.desktop"
              "[Desktop Entry]
Type=Application
Name=Image Viewer
Comment=Show images in segel's glass viewer
Exec=/home/engstrand/.local/bin/imgview %F
Icon=image-x-generic
Terminal=false
NoDisplay=true
Categories=Graphics;Viewer;
MimeType=image/png;image/jpeg;image/webp;
"))

(define %home-desktop-entries
  (simple-service 'familiar-desktop-entries home-xdg-data-files-service-type
                  `(("applications/oilfm.desktop" ,%oilfm-desktop-file)
                    ("applications/imgview.desktop" ,%imgview-desktop-file))))

(define %home-mime-service
  (service home-xdg-mime-applications-service-type
    (home-xdg-mime-applications-configuration
      (default '(("x-scheme-handler/http" . "com.google.Chrome.desktop")
                 ("x-scheme-handler/https" . "com.google.Chrome.desktop")
                 ("text/html" . "com.google.Chrome.desktop")
                 ("inode/directory" . "oilfm.desktop")
                 ("text/markdown" . "view.desktop")
                 ("text/x-markdown" . "view.desktop")
                 ("image/jpeg" . "imgview.desktop")
                 ("image/png" . "imgview.desktop")
                 ("image/webp" . "imgview.desktop"))))))

(define %home-user-dirs-service
  (service home-xdg-user-directories-service-type
    (home-xdg-user-directories-configuration
      (documents "$HOME")
      (music "$HOME")
      (projects "$HOME")
      (publicshare "$HOME")
      (templates "$HOME")
      (videos "$HOME"))))

;; The home service takes SXML or directories, not a file, so splice the rules
;; in from the file Chrome's copy also comes from.
(define %fontconfig-service
  (simple-service 'familiar-fontconfig home-fontconfig-service-type
    (cdr (assq 'fontconfig
               (cdr (call-with-input-file
                        (string-append %repo-dir "/desktop/build/home/fonts.conf")
                      (lambda (port) (xml->sxml port #:trim-whitespace? #t))))))))

;; Flatpak Chrome sandbox cannot read /gnu/store symlinks, so copy fonts.conf.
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
        (copy-file #$(package-asset "desktop/build/home/fonts.conf") file)
        (chmod file #o644))))

(define (feature-familiar-desktop)
  (feature-package-set
   'familiar-desktop
   #:home-packages %desktop-home-packages
   #:system-packages %desktop-system-packages
   #:system-services (list (service bluetooth-service-type
                                    (bluetooth-configuration (auto-enable? #t))))
   #:home-services (list (service home-dbus-service-type)
                         %home-mime-service
                         %home-desktop-entries
                         %home-user-dirs-service
                         %fontconfig-service
                         %chrome-fontconfig-service)
   #:stow-configs '("segel" "sway")))
