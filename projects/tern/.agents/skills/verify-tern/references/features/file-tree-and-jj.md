# File tree and jj

## Sub-features
- `SPC e` editable file tree (`src/clj/tern/tree/`), `LS_COLORS` rendering (`lscolors_test.clj`).
- `SPC g g` `jj` status view, diff inspection, and `varv` integration (`src/clj/tern/varv/`).

## How to get to it (user POV)
- `SPC e` opens the directory buffer where edits rename/create/delete files on save; `SPC g g` opens `jj` status.

## Driving it with kaj / control
Run inside a temp `jj` repo (never the live checkout) inside isolated `kaj`, trigger `SPC e` / `SPC g g`, and assert filesystem and `jj status` side effects. Automated tests: `projects/tern/test/tree/`, `projects/tern/test/varv/`.

## Gotchas
- Never run editable-tree mutation tests in the real repo working directory; always create a temp dir with `jj git init`.
