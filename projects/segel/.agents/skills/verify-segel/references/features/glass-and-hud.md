# Glass and HUD

## Sub-features
- Visuals (`set-visuals!` blur, radius, glass, glass-layers), `perf` stats (`p50-us`, `p99-us`, `direct-scanout`, `blur-run`, `blur-skipped`).
- Annotations (`set-annotations!`, `clear-annotations!`, `annotations`), HUD overlay (`hud_e2e.bb`), and `window-damage`.

## How to get to it (user POV)
- Glass/blur renders behind translucent windows; `Super+Shift+P` shows the perf toast; HUD overlays float above tiled panes.

## Driving it with nested_segel
Run `projects/segel/test/glass_e2e.clj`, `projects/segel/test/hud_e2e.bb`, and inspect `(segel.main/frame-state)` and `(segel.main/perf)` via `nested-segel/ctl`.

## Gotchas
- Software rendering (`segel_soft`) is valid for layout/damage/HUD functional tests, but GPU blur/direct-scanout timing must be measured on the real AGX path (`segel`).
