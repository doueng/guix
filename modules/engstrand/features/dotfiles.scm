(define-module (engstrand features dotfiles)
  #:use-module (engstrand features packages)
  #:use-module (gnu home services)
  #:use-module (gnu packages)
  #:use-module (gnu services)
  #:export (feature-familiar-dotfiles))

(define %home-environment-service
  (simple-service 'familiar-environment home-environment-variables-service-type
    `(;; Tern (features/editor.scm), for git, jj, sudoedit and the rest.
      ("EDITOR" . "tern") ("VISUAL" . "tern")
      ("CC" . "gcc")
      ("COLORTERM" . "truecolor")
      ("XCURSOR_THEME" . "Adwaita")
      ("XCURSOR_SIZE" . "20")
      ("GTK_THEME" . "Adwaita:dark")
      ;; Trust the system nss-certs bundle instead of the roots node and uv
      ;; bundle, which still trusted the compromised eMudhra intermediates.
      ("NODE_OPTIONS" . "--use-openssl-ca")
      ("UV_SYSTEM_CERTS" . "1")
      ;; A rex command finding no server starts one with Rex's allowlist of
      ;; the env, without SSL_CERT_FILE, so git and jj in its panes failed
      ;; certificate checks (T219). Only ghostty-rex and rex-restart start it,
      ;; with the whole session env.
      ("REX_AUTOSTART" . "false")
      ("XDG_DATA_DIRS" . "$XDG_DATA_DIRS:$HOME/.local/share/flatpak/exports/share:/var/lib/flatpak/exports/share"))))

(define (feature-familiar-dotfiles)
  (feature-package-set
   'familiar-dotfiles
   #:home-packages (list (specification->package "stow"))
   #:home-services (list %home-environment-service)))
