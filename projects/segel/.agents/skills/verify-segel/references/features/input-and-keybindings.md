# Input and keybindings

## Sub-features
- Programmatic agent seat (`set-agent-seat!`, `agent-key!`, `agent-pointer!`, `agent-click!`, `agent-button!`, `agent-scroll!`).
- Touchpad config (`set-touchpad!` tap, drag, dwt), gestures (`gesture_e2e.bb`), and Clojure key registry (`segel.keys/register-bind`).

## How to get to it (user POV)
- Key chords dispatch bound Clojure actions immediately; touchpad tap/scroll/gestures route to the focused surface.

## Driving it with nested_segel
Use `projects/segel/test/input_props.clj`, `projects/segel/test/gesture_e2e.bb`, and `nested-segel/ctl` calling `(segel.main/agent-key! ...)` / `(segel.main/agent-click! ...)` while reading `(segel.main/agent-seat-state)`.

## Gotchas
- Never inject synthetic input on the user's live seat; isolate `RODER_SOCKET` inside the nested `segel` temp dir (as `nested_segel.clj` does automatically).
