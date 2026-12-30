# Reload and checkpoint

## Sub-features
- In-place `kaj reload` (exec onto new binary handing over PTYs, screens, scrollback, and tabs via memfd).
- ABI mismatch refusal (`kaj reload-abi` exits 2 without dropping live tabs).
- Signed OSC 7577 resume records (`skal`, `tern`, `varv`, `agy`, `jjui`) flushed to `checkpoint.edn`.

## How to get to it (user POV)
- `kaj reload` or `kaj restart` upgrades a live terminal session without losing shells or scrollback.

## Driving it with kaj ctl
```bash
KAJ_SOCKET="$RT/kaj/kaj.sock" kaj ctl checkpoint
KAJ_SOCKET="$RT/kaj/kaj.sock" kaj reload
KAJ_SOCKET="$RT/kaj/kaj.sock" kaj ctl wait 5000 reloads 1
```
Full automated suite: `bazel test //projects/kaj:reload_e2e_test //projects/kaj:lock_e2e_test`.

## Gotchas
- Always isolate `XDG_STATE_HOME="$RT/state"` so `checkpoint.edn` never overwrites `~/.local/state/kaj/checkpoint.edn`.
- Unset `KAJ_PANE`, `KAJ_NATIVE_FD`, and `OSC7577_TOKEN` in the throwaway daemon env so nested shells don't inherit the caller's session.
