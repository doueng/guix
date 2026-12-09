(define-module (engstrand features dotfiles)
  #:use-module (engstrand features packages)
  #:use-module (gnu home services)
  #:use-module (gnu packages)
  #:use-module (gnu services)
  #:export (feature-familiar-dotfiles))

(define %home-environment-service
  (simple-service 'familiar-environment home-environment-variables-service-type
    `(;; desktop/bin's scripts, which desktop/stow-home links into
      ;; ~/.local/bin, for the whole session: greetd sources ~/.profile, so
      ;; segel, Home Shepherd, Rex and the skal in each tab inherit it, not
      ;; only login bash (T376). desktop/build/home/session-path-test.bb checks it.
      ("PATH" . "$HOME/.local/bin:$PATH")
      ;; Tern (features/editor.scm), for git, jj, sudoedit and the rest.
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
      ;; certificate checks (T219). Only brygga and rex-restart start it,
      ;; with the whole session env.
      ("REX_AUTOSTART" . "false")
      ;; nmtui's theme. In the session env, not fish's conf.d, so skal, Rex
      ;; and launchers see it too (T295). Newt takes slang colour names, not
      ;; lightcyan or lightblue, and ignores NEWT_COLORS_FILE;
      ;; desktop/build/home/newt-colors-test.bb checks it.
      ("NEWT_COLORS"
       . ,(string-join
           '("root=lightgray,black"
             "window=lightgray,black"
             "shadow=black,black"
             "border=cyan,black"
             "title=magenta,black"
             "textbox=lightgray,black"
             "acttextbox=black,cyan"
             "label=lightgray,black"
             "roottext=cyan,black"
             "helpline=gray,black"
             "button=lightgray,gray"
             "actbutton=black,cyan"
             "compactbutton=lightgray,black"
             "checkbox=green,black"
             "actcheckbox=black,green"
             "entry=white,gray"
             "disentry=gray,black"
             "listbox=lightgray,black"
             "actlistbox=black,cyan"
             "sellistbox=magenta,black"
             "actsellistbox=black,magenta"
             "emptyscale=gray,black"
             "fullscale=cyan,black")
           ":"))
      ("XDG_DATA_DIRS" . "$XDG_DATA_DIRS:$HOME/.local/share/flatpak/exports/share:/var/lib/flatpak/exports/share"))))

(define (feature-familiar-dotfiles)
  (feature-package-set
   'familiar-dotfiles
   #:home-packages (list (specification->package "stow"))
   #:home-services (list %home-environment-service)))
