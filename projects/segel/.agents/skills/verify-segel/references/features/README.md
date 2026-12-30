# segel feature map

Sweep order for broad regressions (or open only the file matching your change):

1. [workspaces-and-tiling](workspaces-and-tiling.md): EDN workspace trees, focus/move/float, stash/unstash, dropdown overlays.
2. [focus-and-chrome](focus-and-chrome.md): Chrome click, omnibox, popup, fullscreen, video fullscreen, scroll.
3. [glass-and-hud](glass-and-hud.md): blur/radius/glass layers, annotations, HUD overlays, direct scanout, damage tracking.
4. [input-and-keybindings](input-and-keybindings.md): agent seat (`agent-key!`/`agent-click!`/`agent-scroll!`), touchpad gestures, keyreg bindings.
5. [reload-and-restart](reload-and-restart.md): live Clojure `segel reload`, binary `segel restart`, hotswap, factd survival.
6. [multi-surface-journeys](multi-surface-journeys.md): cross-feature flows (tiled windows + dropdown + reload + restart).

## Entry contract

Every feature file uses the same four H2 headings:
1. `Sub-features`
2. `How to get to it (user POV)`
3. `Driving it with nested_segel`
4. `Gotchas`
