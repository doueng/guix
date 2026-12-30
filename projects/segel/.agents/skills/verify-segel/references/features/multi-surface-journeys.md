# Multi-surface journeys

Journeys spanning multiple `segel` features inside a single nested headless `segel`.

## Tile, dropdown, reload, and restart with clients intact
1. Start nested `segel` via `desktop/lib/nested_segel.clj` with two Wayland clients (`workspaces-and-tiling.md`).
2. Switch workspaces, toggle a dropdown window, and inject a keybind via `agent-key!` (`input-and-keybindings.md`).
3. Trigger `segel reload` with a modified temp `init.clj` and then `hotswap` / restart (`reload-and-restart.md`).
4. Confirm both client windows remain mapped, focus and workspace state match, and `(segel.main/perf)` stays responsive.
