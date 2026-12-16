(define-module (engstrand packages fzf)
  #:use-module (engstrand packages pins)
  #:use-module (engstrand packages release-binary)
  #:use-module ((guix licenses) #:prefix license:))

(define fzf-version (pin 'fzf 'version))

(define-public fzf
  (let ((version fzf-version))
    (release-binary
     #:name "fzf"
     #:version version
     #:uri (string-append "https://github.com/junegunn/fzf/releases/download/v"
                          version "/" "fzf-" version "-linux_arm64.tar.gz")
     #:hash (pin 'fzf 'hash)
     #:install-plan (list (list "fzf" "bin/"))
     #:synopsis "Command-line fuzzy finder"
     #:home-page "https://github.com/junegunn/fzf"
     #:license license:expat)))
