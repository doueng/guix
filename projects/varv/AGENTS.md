# Agent notes

varv, the babashka agent harness (sessions, super-agent controller, Router/Worker, `wf`, Inbox web/iOS).

- State lives in `~/.local/share/bbh` and `~/.local/state/bbh` (`varv.sysenv/app-dir`). Never point a test at it; tests resolve paths through `varv.hermetic`.
- `snabb dev/standalone-e2e.bb` runs a full Router-to-Worker E2E on a throwaway instance and spends Claude quota.
- `vendor/quint` mirrors `desktop/build/quint/src` with Guix module path adjustments; refresh from there.
- Nothing is pushed anywhere unless explicitly requested.
