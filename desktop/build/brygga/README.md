# brygga

[Rex](https://rex.superlogical.com) client: Babashka hub (`src/brygga/`) + C Wayland/libghostty-vt pane renderer (`csrc/brygga-panes.c`) + in-process `rexmux.engine`.

## Architecture

- `src/brygga/`: Rex control/data connections (`rex.clj`, `ws.clj`), Kitty key encoding (`keys.clj`), state model (`model.clj`), tab/pane naming (`names.clj`), hints (`hints.clj`), slot/window placement (`slots.clj`, `place.clj`), windows hub (`windows.clj`), entrypoint (`main.clj`).
- `csrc/brygga-panes.c`: Wayland window per Rex pane (`dev.engstrand.RexPane`), rendered via `libghostty-vt` over the hub's Unix socket (`brygga-windows-$WAYLAND_DISPLAY.sock`).
- `desktop/configs/brygga/config.edn`: servers, leader file, `:term-nav`, `:shell`, `:startup` session, `:tailscale`.

## Build & Reload

- `make build NAME=brygga` (or `snabb build.bb`): compiles `target/brygga-panes` and `target/vpointer`.
- `rex -C brygga do mx.client.reload`: reloads `.clj` and `config.edn` without restarting pane windows.
- `make rex` (`desktop/bin/brygga`): starts or attaches to the hub.

## Tests

- `make test ONLY=brygga`: unit/property tests (`snabb test`), Quint checks (`snabb verify:quint`), `verify:reconnect`, `verify:tabs`, `verify:sync`.
- `make verify ONLY=brygga`: TLC model checking (`snabb verify:quint-mc`), live display & E2E suites (`bb.edn`).
