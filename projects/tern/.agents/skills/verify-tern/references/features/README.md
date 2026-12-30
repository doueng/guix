# Tern feature map

Sweep order for broad regressions (or open only the file matching your change):

1. [navigation-and-search](navigation-and-search.md): modal motions, `SPC SPC` find file, `SPC /` project search, `SPC ,` switch buffer, `s` jump, `SPC h k` describe key.
2. [editing-and-folds](editing-and-folds.md): modal edits, paste/clipboard, Malm-verified `fold_core`/`motion_kernel`, line numbers, wrap, read-only guards.
3. [file-tree-and-jj](file-tree-and-jj.md): `SPC e` editable file tree, `SPC g g` `jj` status, file colors.
4. [control-and-reload](control-and-reload.md): TCP control port (`PID.edn`), `SPC h r r` config reload, `SPC q r` in-place restart, OSC 7577 resume.
5. [multi-surface-journeys](multi-surface-journeys.md): cross-feature flows (split + search + edit + reload + resume inside `kaj`).

## Entry contract

Every feature file uses the same four H2 headings:
1. `Sub-features`
2. `How to get to it (user POV)`
3. `Driving it with kaj / control`
4. `Gotchas`
