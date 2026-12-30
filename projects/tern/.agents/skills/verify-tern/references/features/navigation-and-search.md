# Navigation and search

## Sub-features
- Doom-style leader keys: `SPC SPC` find file, `SPC /` project search, `SPC ,` switch buffer, `s` jump, `SPC h k` describe key, `SPC h e` messages.
- Splits, window focus, and buffer switching.

## How to get to it (user POV)
- Press `SPC` in normal mode to open leader dispatch; `Esc` cancels any picker or chord.

## Driving it with kaj / control
Launch `tern` in an isolated `kaj` daemon (`projects/kaj/drive/kajdrive.clj`) and send base64 keystrokes via `kaj ctl input`, asserting rendered rows with `kaj ctl wait ... text` and `kaj ctl read`. Automated coverage: `projects/tern/test/kaj/kaj_screen.clj`, `projects/tern/test/screen.clj`.

## Gotchas
- `Esc` vs `Alt` disambiguation relies on terminal escape timing (`projects/tern/test/esc_alt_prop.clj`); send chords atomically in one `kaj ctl input` call.
- `tern` runs in alt-screen, so `kaj ctl read` returns only visible rows.
