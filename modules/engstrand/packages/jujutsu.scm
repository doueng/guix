(define-module (engstrand packages jujutsu)
  #:use-module (engstrand packages pins)
  #:use-module (engstrand packages release-binary)
  #:use-module ((guix licenses) #:prefix license:))

(define jujutsu-version (pin 'jujutsu 'version))

(define-public jujutsu
  (let ((version jujutsu-version))
    (release-binary
     #:name "jujutsu"
     #:version version
     #:uri (string-append "https://github.com/jj-vcs/jj/releases/download/v"
                          version "/" "jj-v" version "-aarch64-unknown-linux-musl.tar.gz")
     #:hash (pin 'jujutsu 'hash)
     #:install-plan (list (list "jj" "bin/"))
     #:synopsis "Git-compatible version control system"
     #:home-page "https://github.com/jj-vcs/jj"
     #:license license:asl2.0)))
