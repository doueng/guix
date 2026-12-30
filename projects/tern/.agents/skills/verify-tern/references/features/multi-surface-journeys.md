# Multi-surface journeys

Journeys spanning multiple Tern subsystems inside an isolated `kaj` daemon.

## Split, edit, reload config, and resume
1. Launch `tern` on a temp `jj` repo inside isolated `kaj` with temp `XDG_RUNTIME_DIR` and `HOME`.
2. Open file A, split and open file B (`navigation-and-search.md`), edit and save A (`editing-and-folds.md`).
3. Write a broken `init.clj` under temp `HOME/.config/tern/init.clj`, trigger `SPC h r r`, confirm error in `:messages` and intact prior bindings (`control-and-reload.md`).
4. Fix `init.clj`, reload cleanly, quit via `:q`, and confirm OSC 7577 resume record cleared and disk contents match.
