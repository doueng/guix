# Install and maintain bindings

## Apply changes

1. `snabb desktop/stow-home`
2. Save `~/.config/segel/init.clj` (`Super+,`) to hot-reload segel.
3. Ghostty: `Ctrl+Alt+Shift+R`.
4. `remap.edn`: `roder reload`.

## Edit leader (`leader.edn`)

1. Edit `desktop/configs/keybindings/leader.edn` (read at runtime by keyleader and palette; Kaj's `Alt+Space` tree lives in `desktop/configs/segel/init.clj` `kaj-leader`).
2. `snabb desktop/build/keybindings/generate.bb`
3. `make test ONLY=keybindings`
4. `snabb desktop/stow-home && make refresh`

## Add direct desktop shortcut

1. Add `keys/register-bind` on `segel.main/keyreg` in `desktop/configs/segel/init.clj`.
2. Add entry to `desktop/configs/keybindings/bindings.edn`, run `snabb desktop/build/keybindings/generate.bb`, then `make test ONLY=keybindings`.
3. Terminal listing: `keyguide --list`.

## Add application layer (`remap.edn`)

1. Focus app, get class: `segel ctl '[:hyprctl "activewindow"]'` (segel answers in hyprctl's JSON shape).
2. Map class in `:apps` of `desktop/configs/keybindings/remap.edn`.
3. Override keys in `:cmd` with `[:app {:name ACTION} DEFAULT]`.
4. Add cases to `desktop/build/roder/chords.bb`, run `cd desktop/build/roder && snabb check`.
5. `roder reload`.

## Vimium aliases

Private Vimium settings are not tracked (`blob:chrome-extension://` URLs are transient).

1. `Cmd+/` -> Chrome and Vimium -> Vimium options; back up settings.
2. Append `desktop/configs/vimium/keybindings.txt` (`gb`, `g/`, `gh`, `gl`; no `unmapAll`) to Custom key mappings, resolving conflicts.
3. Save and verify `g?` on a normal web page (Vimium cannot run on `chrome://` or Chrome Web Store).

## Verification

- `make test ONLY=keybindings`
- `ghostty +validate-config`
- Decisions/gaps: `desktop/build/keybindings/decisions.tsv`.
