(define-module (engstrand packages bombadil)
  #:use-module (engstrand packages pins)
  #:use-module (engstrand packages release-binary)
  #:use-module ((guix licenses) #:prefix license:))

(define bombadil-version (pin 'bombadil 'version))

(define-public bombadil
  (let ((version bombadil-version))
    (release-binary
     #:name "bombadil"
     #:version version
     #:uri (string-append "https://github.com/antithesishq/bombadil/releases/download/v"
                          version "/bombadil-aarch64-linux")
     #:hash (pin 'bombadil 'hash)
     #:file "bombadil"
     #:install-plan '(("bombadil" "bin/"))
     #:synopsis "Property-based testing for web and terminal UIs"
     #:home-page "https://github.com/antithesishq/bombadil"
     #:license license:expat)))
