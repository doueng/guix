(define-module (engstrand features shell)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages skal)
  #:use-module (engstrand packages fd)
  #:use-module (engstrand packages fzf)
  #:use-module (engstrand packages zoxide)
  #:use-module (gnu home services shells)
  #:use-module (gnu packages)
  #:use-module (gnu services)
  #:use-module (guix gexp)
  #:export (feature-familiar-shell))

(define %shell-home-packages
  (append
   ;; skal (T247, T274) is the interactive terminal shell.
   (list fzf zoxide fd skal)
   (map specification->package
        '("ripgrep"
          "git"
          "direnv"
          "jq"
          "bat"
          "btop"))))

(define (feature-familiar-shell)
  (feature-package-set
   'familiar-shell
   #:home-packages %shell-home-packages
   #:home-services
   (list (service home-bash-service-type
                  (home-bash-configuration
                   ;; A Rex tab that names no shell, as the phone app's do,
                   ;; runs this login bash, which starts skal (T328).
                   ;; ~/.local/bin is on PATH from the session env
                   ;; (features/dotfiles.scm), which ~/.profile sets first.
                   (bash-profile
                    (list (package-asset "desktop/build/home/rex-skal.bash_profile"))))))))
