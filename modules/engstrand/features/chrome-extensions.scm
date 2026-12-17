(define-module (engstrand features chrome-extensions)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (gnu home services)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (guix gexp)
  #:export (feature-familiar-chrome-extensions))

(define %chrome-dir "guix/desktop/build/chrome")

;; Read-only unpacked extensions, plus write access to the XDG launcher and icon
;; dirs so Chrome can install and remove PWA shortcuts (chrome://apps).
(define %flatpak-grants-service
  (simple-service 'familiar-ext-reload-flatpak-grants home-activation-service-type
    #~(let ((flatpak "/run/current-system/profile/bin/flatpak"))
        (when (file-exists? flatpak)
          (system* flatpak "override" "--user"
                   (string-append "--filesystem=~/" #$%chrome-dir ":ro")
                   "--filesystem=~/.local/share/applications:create"
                   "--filesystem=~/.local/share/icons:create"
                   "com.google.Chrome")))))

(define %hub-service
  (simple-service 'familiar-ext-reload home-shepherd-service-type
    (list (home-forkexec-service
           'ext-reload
           '("~/.local/bin/ext-reload" "serve")
           "Hub between the ext-reload command and its Chrome helper extension."))))

(define (feature-familiar-chrome-extensions)
  (feature-package-set
   'familiar-chrome-extensions
   #:home-services (list %flatpak-grants-service %hub-service)))
