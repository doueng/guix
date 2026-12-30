# kaj

Single-threaded Zig + Malm SGTG v2 terminal session multiplexer daemon (`$XDG_RUNTIME_DIR/kaj/kaj.sock`, `kaj.pid`, `kaj.lock`).

## Commands

- `kaj server [--empty]` — run session daemon (exclusive `flock` on `kaj.lock`; one per session).
- `kaj status` — JSON status (`pid`, `started_ms`, `exe`, `abi`, `reloads`, `wayland_state`, tabs, `windows`, `pair_focus`).
- `kaj reload` / `kaj reload-abi` — in-place `exec` onto a new build, handing over PTYs, screens, 4096-row scrollback (`src/scrollback.zig`), and tabs via memfd (refuses ABI mismatch with exit 2; falls back on read error).
- `kaj restart` — tries `kaj reload` first; falls back to checkpointed restart (same as `mux-terminal --restart`).
- `kaj ctl <cmd>`:
  - `tab.new [--env K=V ...] [--] [<exe> [args...]]`, `tab.{close,next,prev,select N}`
  - `window.new [--class C] [--title T] [--env K=V ...] [--wait] [--] <exe> [args...]`
  - `pane.edit_scrollback [id]`, `pane.resize <id> <cols> <rows>`, `cursor [id]`
  - `redraw` (`pane.redraw`, `relayout`), `checkpoint`, `phone.frame <id>`
  - `wait <ms> text <pane> <base64> | wayland <0|1> | reloads <n> | settled`
  - Raw socket escapes for whitespace/empty args: `\s`, `\t`, `\n`, `\r`, `\\`, `\0` (`src/ctl_args.zig`).

## Runtime notes

- **Resume & reconnect:** Signed OSC 7577 records (`skal`, `tern`, `pi`, `jjui`, `varv`, `agy`) persist to `~/.local/state/kaj/checkpoint.edn`. Reconnects automatically when `segel` restarts; tab reconciliation over `$SEGEL_SOCKET` runs only with a live Wayland connection.
- **Clipboard:** Supports OSC 52 write (up to 1 MiB); never answers queries.
- **Test driver:** `drive/kajdrive.clj` drives programs inside an isolated headless `kaj` (used by `skal` and `tern` E2E tests).

## Build & test

```sh
bazel build //projects/kaj:kaj
bazel test --config=fast //projects/kaj/...          # unit, Malm modules/diff, virke_guard, lint
bazel test //projects/kaj:e2e_test                   # also reload_e2e_test, lock_e2e_test, segel_e2e_suite_test
zig build test
```
