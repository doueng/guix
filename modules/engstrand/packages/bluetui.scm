(define-module (engstrand packages bluetui)
  #:use-module (engstrand packages pins)
  #:use-module (engstrand packages release-binary)
  #:use-module ((guix licenses) #:prefix license:))

(define bluetui-version (pin 'bluetui 'version))

(define-public bluetui
  (let ((version bluetui-version))
    (release-binary
     #:name "bluetui"
     #:version version
     #:uri (string-append "https://github.com/pythops/bluetui/releases/download/v"
                          version "/bluetui-aarch64-linux-musl")
     #:hash (pin 'bluetui 'hash)
     #:file "bluetui"
     #:install-plan '(("bluetui" "bin/"))
     #:synopsis "Terminal user interface for managing Bluetooth devices"
     #:home-page "https://github.com/pythops/bluetui"
     #:license license:gpl3)))
