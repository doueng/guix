(define-module (engstrand packages shfmt)
  #:use-module (engstrand packages pins)
  #:use-module (engstrand packages release-binary)
  #:use-module ((guix licenses) #:prefix license:))

(define shfmt-version (pin 'shfmt 'version))

(define-public shfmt
  (let ((version shfmt-version))
    (release-binary
     #:name "shfmt"
     #:version version
     #:uri (string-append "https://github.com/mvdan/sh/releases/download/v"
                          version "/" "shfmt_v" version "_linux_arm64")
     #:hash (pin 'shfmt 'hash)
     #:file "shfmt"
     #:install-plan (list (list "shfmt" "bin/"))
     #:synopsis "Shell script formatter"
     #:home-page "https://github.com/mvdan/sh"
     #:license license:bsd-3)))
