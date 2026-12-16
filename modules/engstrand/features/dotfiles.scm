(define-module (engstrand features dotfiles)
  #:use-module (engstrand features packages)
  #:use-module (gnu home services)
  #:use-module (gnu packages)
  #:use-module (gnu services)
  #:export (feature-familiar-dotfiles))

(define %home-environment-service
  (simple-service 'familiar-environment home-environment-variables-service-type
    `(("PATH" . "$HOME/.local/bin:$PATH")
      ("EDITOR" . "tern") ("VISUAL" . "tern")
      ("CC" . "gcc")
      ("COLORTERM" . "truecolor")
      ("XCURSOR_THEME" . "Adwaita")
      ("XCURSOR_SIZE" . "20")
      ("GTK_THEME" . "Adwaita:dark")
      ;; Use system nss-certs instead of node/uv bundled CAs.
      ("NODE_OPTIONS" . "--use-openssl-ca")
      ("UV_SYSTEM_CERTS" . "1")
      ;; Rex autostart strips env (including SSL_CERT_FILE); let brygga start it with the session env.
      ("REX_AUTOSTART" . "false")
      ;; Newt ignores NEWT_COLORS_FILE and only accepts slang color names.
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
