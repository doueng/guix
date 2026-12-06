# Install and maintain the bindings

## Apply desktop changes

1. Run `bb desktop/stow-home` from the repository root.
2. Save `~/.config/segel/init.clj` (Super+Comma opens it) if segel's bindings changed; segel reloads it on save.
3. Reload Ghostty's configuration with Ctrl+Alt+Shift+R.
4. Reload the ghostty-rex client with `make refresh`.

A change to `remap.edn` needs `keyway reload`.

## Add or change a leader sequence

1. Edit `desktop/configs/keybindings/leader.edn`. Give the entry an action for each context that should have it.
2. Run `bb desktop/build/keybindings/generate.bb` from the repository root.
3. Run `make test ONLY=keybindings`.
4. Run `bb desktop/stow-home` if the change added a file, then `make refresh`.

The ghostty-rex leader, the desktop hints, and the palette, including its IntelliJ rows, read `leader.edn` at run time.

## Add a direct desktop shortcut

1. Bind it in `desktop/configs/segel/init.clj` (`keys/register-bind` on `segel.main/keyreg`); segel reloads the file on save.
2. List it for Cmd+/ in `desktop/configs/keybindings/bindings.edn`, then run `bb desktop/build/keybindings/generate.bb` from the repository root.
3. Run `make test ONLY=keybindings`.

Use `keyguide --list` for a terminal reference.
The existing inventory command also includes native application bindings.

## Add an application layer

1. Focus the application and read its class from `segel ctl '[:hyprctl "activewindow"]'`.
2. Map the class to an app name in `:apps` of `desktop/configs/keybindings/remap.edn`, like `:intellij`.
3. For each Cmd key whose chord differs there, give that key's action in the `:cmd` layer an `[:app {:name ACTION} DEFAULT]` case. The app is read when the key is pressed, so Cmd held across a focus change still uses the app it was pressed in.
4. Add a case for each changed chord to `desktop/build/keyway/chords.bb`, then run `cd desktop/build/keyway && bb check`, which replays every case through `keyway sim`.
5. Run `keyway reload`. keyway reads `~/.config/keybindings/remap.edn` in place, so no switch is needed.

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

Run `make test ONLY=keybindings` for the generated files and the leader, palette, hint and keylog tests.
Run `ghostty +validate-config` after Ghostty changes.
Run `cd desktop/build/ghostty-rex && bb verify:hints` to check segel's window hints over Rex panes in a nested segel on the hidden display (`test/rexg/nested_segel.clj` starts one for any test).

`desktop/build/keybindings/decisions.tsv` records this implementation's decisions and verification gaps.
