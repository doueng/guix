(define-module (engstrand packages shellcheck)
  #:use-module (engstrand packages pins)
  #:use-module (engstrand packages release-binary)
  #:use-module ((guix licenses) #:prefix license:))

(define shellcheck-version (pin 'shellcheck 'version))

(define-public shellcheck
  (let ((version shellcheck-version))
    (release-binary
     #:name "shellcheck"
     #:version version
     #:uri (string-append "https://github.com/koalaman/shellcheck/releases/download/v"
                          version "/" "shellcheck-v" version ".linux.aarch64.tar.xz")
     #:hash (pin 'shellcheck 'hash)
     #:install-plan (list (list (string-append "shellcheck-v" version "/shellcheck") "bin/"))
     #:synopsis "Static analysis tool for shell scripts"
     #:home-page "https://www.shellcheck.net/"
     #:license license:gpl3+)))
