(define-module (engstrand features view)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (gnu home services)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu home services xdg)
  #:use-module (gnu services)
  #:use-module (guix gexp)
  #:export (feature-familiar-view))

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

(define %view-desktop-entry
  (simple-service 'familiar-view-desktop-entry home-xdg-data-files-service-type
                  `(("applications/view.desktop" ,%view-desktop-file))))

(define %view-service
  (simple-service 'familiar-view home-shepherd-service-type
    (list (home-forkexec-service
           'view
           '("~/.local/bin/view" "serve")
           "Serve live-reloading Markdown, Org and HTML pages on 127.0.0.1:7341."))))

(define (feature-familiar-view)
  (feature-package-set
   'familiar-view
   #:home-services (list %view-service %view-desktop-entry)))
