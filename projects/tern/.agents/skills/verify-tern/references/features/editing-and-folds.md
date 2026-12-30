# Editing and folds

## Sub-features
- Vim modal editing, bracketed paste (`projects/tern/test/paste_e2e.clj`), OSC 52 clipboard (`projects/tern/test/clipboard_e2e.sh`).
- Malm/Z3-verified `fold_core` and `motion_kernel`, soft wrap (`wrap.clj`), line numbers (`line_numbers.clj`), read-only buffers (`readonly.clj`).

## How to get to it (user POV)
- Standard normal/insert/visual editing, fold toggle/open/close, and `:w` save.

## Driving it with kaj / control
Drive edits via isolated `kaj ctl input` / `kaj ctl paste` against a temp file, then read both the screen (`kaj ctl read`) and the saved file on disk. Run `bazel test --config=fast //projects/tern/...` to check Malm cores and Clojure tests.

## Gotchas
- Verify edits on disk after `:w`, not just in the terminal grid — a silent write failure can still look updated on screen.
- Bracketed paste requires `kaj ctl paste` (not `input`) to exercise DEC `?2004`.
