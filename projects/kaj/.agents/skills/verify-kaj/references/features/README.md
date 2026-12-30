# kaj feature map

Sweep order for broad regressions (or open only the file matching your change):

1. [tabs-and-panes](tabs-and-panes.md): tab lifecycle, focus, selection, guards, input/paste.
2. [scrollback-and-hints](scrollback-and-hints.md): 4096-row scrollback, `$EDITOR` scrollback edit, URL/path hints, OSC 52 clipboard.
3. [reload-and-checkpoint](reload-and-checkpoint.md): memfd `kaj reload`, ABI mismatch refusal, OSC 7577 checkpoint/resume.
4. [wayland-and-segel](wayland-and-segel.md): nested headless `segel` attach, SGTG v2 redraw, compositor restart reconnect.
5. [multi-surface-journeys](multi-surface-journeys.md): cross-feature flows (TUI + reload + segel reconnect + phone frame).

## Entry contract

Every feature file uses the same four H2 headings:
1. `Sub-features`
2. `How to get to it (user POV)`
3. `Driving it with kaj ctl`
4. `Gotchas`
