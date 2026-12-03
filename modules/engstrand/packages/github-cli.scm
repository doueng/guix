(define-module (engstrand packages github-cli)
  #:use-module (engstrand packages release-binary)
  #:use-module ((guix licenses) #:prefix license:))

(define github-cli-version "2.103.3")

(define-public github-cli
  (let ((version github-cli-version)
        (dir (string-append "gh_" github-cli-version "_linux_arm64")))
    (release-binary
     #:name "github-cli"
     #:version version
     #:uri (string-append "https://github.com/cli/cli/releases/download/v"
                          version "/" dir ".tar.gz")
     #:hash "0qyf0qrpn7q2fzv253ws6bljhn57kjvb9dkcmigpz1684cixycpf"
     #:install-plan (list (list (string-append dir "/bin/gh") "bin/gh")
                          (list (string-append dir "/share") "share"))
     #:synopsis "GitHub's official command-line tool"
     #:home-page "https://cli.github.com/"
     #:license license:expat)))
