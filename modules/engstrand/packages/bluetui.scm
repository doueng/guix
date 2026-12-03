(define-module (engstrand packages bluetui)
  #:use-module (engstrand packages release-binary)
  #:use-module ((guix licenses) #:prefix license:))

(define bluetui-version "0.8.2")

(define-public bluetui
  (let ((version bluetui-version))
    (release-binary
     #:name "bluetui"
     #:version version
     #:uri (string-append "https://github.com/pythops/bluetui/releases/download/v"
                          version "/bluetui-aarch64-linux-musl")
     #:hash "0d3dmpagk2mgg4c5rikgzh81hbaam6rwp8h052q52kmgpdhm128i"
     #:file "bluetui"
     #:install-plan '(("bluetui" "bin/"))
     #:synopsis "Terminal user interface for managing Bluetooth devices"
     #:home-page "https://github.com/pythops/bluetui"
     #:license license:gpl3)))
