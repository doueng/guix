(define-module (engstrand packages github-cli)
  #:use-module (engstrand packages pins)
  #:use-module (engstrand packages release-binary)
  #:use-module ((guix licenses) #:prefix license:))

(define github-cli-version (pin 'github-cli 'version))

(define-public github-cli
  (let ((version github-cli-version)
        (dir (string-append "gh_" github-cli-version "_linux_arm64")))
    (release-binary
     #:name "github-cli"
     #:version version
     #:uri (string-append "https://github.com/cli/cli/releases/download/v"
                          version "/" dir ".tar.gz")
     #:hash (pin 'github-cli 'hash)
     #:install-plan (list (list (string-append dir "/bin/gh") "bin/gh")
                          (list (string-append dir "/share") "share"))
     #:synopsis "GitHub's official command-line tool"
     #:home-page "https://cli.github.com/"
     #:license license:expat)))
