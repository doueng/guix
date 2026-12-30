# Focus and Chrome

## Sub-features
- Activation and focus handoff (`activation_mbt.clj`), Chrome tab integration (`set-chrome-tabs!`, `set-page-fullscreen!`, `toggle-chrome-shell!`).
- Chrome click, omnibox, popup, scroll, and video fullscreen behavior.

## How to get to it (user POV)
- Click into Chrome omnibox/page, open popups, enter/exit page or video fullscreen, and scroll smoothly without losing focus.

## Driving it with nested_segel
Use isolated Chrome (`--user-data-dir=$(mktemp -d)`) inside `test-display` / `nested_segel` via the dedicated scripts in `projects/segel/test/`: `chrome_click_e2e.bb`, `chrome_omnibox_e2e.bb`, `chrome_popup_e2e.bb`, `chrome_fullscreen_e2e.bb`, `chrome_video_fullscreen_e2e.bb`, `chrome_scroll_e2e.bb`.

## Gotchas
- Never launch Chrome against the user's real profile or without `--user-data-dir`.
- Kill only the child Chrome PID/PGID you started; never `pkill chrome`.
