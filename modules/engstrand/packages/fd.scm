(define-module (engstrand packages fd)
  #:use-module (engstrand packages pins)
  #:use-module (engstrand packages release-binary)
  #:use-module ((guix licenses) #:prefix license:))

(define fd-version (pin 'fd 'version))

(define-public fd
  (let ((version fd-version))
    (release-binary
     #:name "fd"
     #:version version
     #:uri (string-append "https://github.com/sharkdp/fd/releases/download/v"
                          version "/" "fd-v" version "-aarch64-unknown-linux-musl.tar.gz")
     #:hash (pin 'fd 'hash)
     #:install-plan (list (list (string-append "fd-v" version "-aarch64-unknown-linux-musl/fd") "bin/")
                          (list (string-append "fd-v" version "-aarch64-unknown-linux-musl/fd.1") "share/man/man1/")
                          (list (string-append "fd-v" version "-aarch64-unknown-linux-musl/autocomplete/fd.fish") "share/fish/vendor_completions.d/"))
     #:synopsis "Simple, fast alternative to find"
     #:home-page "https://github.com/sharkdp/fd"
     #:license license:expat)))
