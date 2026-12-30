# Reload and restart

## Sub-features
- Live Clojure reload (`segel reload [DIR]`) swapping `~/.config/segel/init.clj` without dropping windows.
- In-place binary upgrade (`segel restart` / `hotswap_e2e.clj`) and `factd` restart resilience (`facts_restart_e2e.clj`).

## How to get to it (user POV)
- Save `~/.config/segel/init.clj` for instant reload, or run `segel restart` after rebuilding to upgrade in place.

## Driving it with nested_segel
Run `projects/segel/test/hotswap_e2e.clj` and `projects/segel/test/facts_restart_e2e.clj` against nested `segel`, verifying window list, active workspace, and focus survive across reload/restart.

## Gotchas
- Verify a broken `init.clj` fails cleanly without crashing the frame loop or losing existing keybindings.
