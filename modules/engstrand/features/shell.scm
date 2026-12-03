(define-module (engstrand features shell)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages cljsh)
  #:use-module (engstrand packages fd)
  #:use-module (engstrand packages fish)
  #:use-module (engstrand packages fzf)
  #:use-module (engstrand packages zoxide)
  #:use-module (gnu home services shells)
  #:use-module (gnu packages)
  #:use-module (gnu services)
  #:use-module (guix gexp)
  #:export (feature-familiar-shell))

(define %shell-home-packages
  (append
   ;; cljsh (T247, T274) is the interactive terminal shell; fish stays available.
   (list fish fzf zoxide fd cljsh)
   (map specification->package
        '("ripgrep"
          "git"
          "neovim"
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
                   ;; Rex resumes a pane's program (OSC 7577, T234) through
                   ;; the login shell, bash, which then finds the launchers
                   ;; there, such as bbh, emacs-bbh, jjui and rex-ssh, as fish does.
                   (bash-profile
                    (list (plain-file "local-bin.sh"
                                      "export PATH=\"$HOME/.local/bin:$PATH\"\n"))))))))
