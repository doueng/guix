# Install and maintain the bindings

## Apply desktop changes

1. Run `bb desktop/stow-home` from the repository root.
2. Run `hyprctl reload`.
3. Run `hyprctl configerrors` and confirm that the output is empty.
4. Reload Ghostty's configuration with Ctrl+Alt+Shift+R.
5. Reload the ghostty-rex client with `make refresh`.
6. Restart Neovim after installing missing plugins, such as smart-splits, with `:Lazy install`.
7. Reload Doom with Space h r r, or restart Emacs.
8. Start the which-key panel listener once with `setsid -f ~/.local/bin/keyleader listen`. Hyprland starts it at later logins. A second copy exits immediately.

A change to `kanata.kbd` also needs `make switch`; the steps above do not reload kanata.

## Add or change a leader sequence

1. Edit `desktop/configs/keybindings/leader.edn`. Give the entry an action for each context that should have it.
2. Run `bb desktop/build/keybindings/generate.bb` from the repository root.
3. Run `make test ONLY=keybindings`.
4. Run `bb desktop/stow-home` if the change added a file, then `hyprctl reload` and `make refresh`.
5. Restart Neovim, reload Doom with Space h r r, and reload IdeaVim with `:source ~/.ideavimrc` in IntelliJ.

The ghostty-rex leader, the desktop hints, and the desktop palette read `leader.edn` at run time.
Hyprland only runs the keys compiled into `hypr/leader.lua`. Until you regenerate and reload, the palette can list a sequence that Hyprland does not bind.
Run `keyleader --verify-hypr` after `hyprctl reload`. It fails when Hyprland's loaded leader binds differ from `leader.edn`.

## Add a direct desktop shortcut

1. Edit `desktop/configs/keybindings/bindings.edn`.
2. Run `bb desktop/build/keybindings/generate.bb` from the repository root. It rewrites `hypr/keybindings.lua`.

3. Run `make test ONLY=keybindings`.
4. Run `hyprctl reload`.

Use `keyguide --list` for a terminal reference.
The existing inventory command also includes native application bindings.

## Add an application layer

1. Focus the application and read its class from `hyprctl -j activewindow`.
2. Map the class to an app name in `:apps` of `desktop/configs/keybindings/remap.edn`, like `:intellij`.
3. For each Cmd key whose chord differs there, give that key's action in the `:cmd` layer an `[:app {:name ACTION} DEFAULT]` case. The app is read when the key is pressed, so Cmd held across a focus change still uses the app it was pressed in.
4. While kanata is the fallback, mirror the change in `desktop/kanata.kbd`: an empty `deflayermap` named for the app and a `((base-layer <name>))` branch in the key's `switch`.
5. Add a case for each changed chord to `desktop/build/keybindings/kanata-test.bb`, then run `cd desktop/build/keyway && bb check`, which replays every case through kanata and keyway and compares them.
6. Run `keyway reload`. keyway reads `~/.config/keybindings/remap.edn` in place, so no switch is needed.

keyway looks the class up on every focus change, so a class that reuses an existing app needs only step 2 and `keyway reload`.

## Add Vimium aliases without replacing settings

The supplied `blob:chrome-extension://...` URL is a temporary browser object, not a portable configuration file.
The repository does not contain its settings. Existing exclusions, search engines, and custom mappings must remain private.

1. Open Cmd+/ and choose Chrome and Vimium, then Vimium options.
2. Download a backup from Vimium's options page before editing.
3. Read `desktop/configs/vimium/keybindings.txt`.
4. Append its mappings to the Custom key mappings field, resolving any existing bindings for the same sequences first.
5. Save changes.
6. On a normal web page, press `g?` and confirm that the help opens.

The aliases add `gb` for tab search, `g/` for page search, `gh` for back, and `gl` for forward.
All Vimium defaults remain available. No `unmapAll` is used.
Use the extension's site exclusions for web IDEs and applications that need their own plain-letter shortcuts.
Vimium cannot run on Chrome internal pages or the Chrome Web Store.

## Run verification

Run `make test ONLY=keybindings` for the registry, Doom coach tests, and Neovim motion tests.
The Neovim check uses the installed user configuration and needs its plugins installed.
Run `make test ONLY=doom` after Doom changes.
Run `ghostty +validate-config` after Ghostty changes.
Run `bb desktop/build/keybindings/verify.bb` to exercise Ctrl+Alt+0, Cmd+Space, Cmd+/, Escape and Alt+Space through kanata on the live desktop.
That check temporarily changes workspaces, enters the desktop leader with Cmd+Space, opens the guide with Cmd+/, sends Alt+Space to the Rex window, and restores the original workspace.
Run `bb desktop/build/keybindings/hypr-nested.bb` to load `hypr/hyprland.lua` in a nested Hyprland and type the leader, Ctrl+Alt and Cmd+Space keys into it with wtype. The nested window stays on a hidden special workspace, so it does not take focus.

`desktop/build/keybindings/decisions.tsv` records this implementation's decisions and verification gaps.
