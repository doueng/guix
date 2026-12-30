# Tabs and panes

## Sub-features
- Open tabs (`tab.new` inheriting cwd or explicit `--env`/command), rename, select (1..8, 9=last), next/prev, reorder (`move_left`/`move_right`).
- Close specific pane (`tab.close PANE_ID`) with working/blocked guard and `--force` override.
- Raw UTF-8/VT input (`input`), bracketed paste (`paste`), and resize (`pane.resize`).

## How to get to it (user POV)
- `Alt+Space` chords or `mux-tab` / `kaj ctl` in a terminal tab.
- Closing a tab with an active agent/process prompts or blocks unless forced.

## Driving it with kaj ctl
```bash
P=$(KAJ_SOCKET="$RT/kaj/kaj.sock" kaj ctl tab.new -- /bin/sh | jq -r .pane_id)
KAJ_SOCKET="$RT/kaj/kaj.sock" kaj ctl input "$P" "$(printf 'echo hi\r' | base64 -w0)"
KAJ_SOCKET="$RT/kaj/kaj.sock" kaj ctl wait 5000 text "$P" "$(printf 'hi' | base64 -w0)"
KAJ_SOCKET="$RT/kaj/kaj.sock" kaj ctl read "$P"
KAJ_SOCKET="$RT/kaj/kaj.sock" kaj ctl tab.close "$P" --force
```
For scripted Clojure tests, use `projects/kaj/drive/kajdrive.clj` or `bazel test //projects/kaj:e2e_test`.

## Gotchas
- `tab.close` without a pane ID targets the active pane — always pass explicit `PANE_ID`.
- Alt-screen TUIs (`tern`, `varv inbox`, `jjui`) ignore `SCROLLBACK_LINES` in `kaj ctl read`.
- Whitespace/empty args on the raw socket use `\s`, `\t`, `\n`, `\r`, `\\`, `\0` (`src/ctl_args.zig`).
