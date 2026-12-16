# Guix

Personal GNU Guix System and Guix Home configuration for an M1 MacBook Air (Asahi), booting from the internal Btrfs root and EFI system partition. macOS remains an independent recovery environment.

## Repository layout

- [`Makefile`](Makefile) — primary user workflows (`make help` lists every target; see [`docs/make-commands.html`](docs/make-commands.html)).
- [`channels.scm`](channels.scm) — pinned Guix channel commit (`make pull` applies updates).
- [`checkouts.lock`](checkouts.lock) — pinned commits and store hashes for sibling project checkouts (`desktop/bin/checkouts`).
- `modules/engstrand/` — Guix Scheme layer:
  - `topology.scm` — shared host, user, tailnet, and substitute-URL constants.
  - `asahi/` & `build/` — M1 kernel, firmware, m1n1/u-boot bootloader, audio, and video support.
  - `services/` — reusable Guix system services (e.g. Tailscale).
  - `packages/` — custom package definitions and asset/Zig build helpers.
  - `features/` — composable Home and system feature modules.
  - `system/` — machine operating-system definitions (laptop, Hetzner remote builder, reader).
  - `config.scm` — top-level `%familiar-os` and `%familiar-home` definitions.
- `desktop/` — desktop entrypoints, configs, tools, and checks:
  - `system.scm`, `home.scm`, `builder.scm`, `bootloader.scm`, `system-facts.scm`, `gc-generations.scm`, `bootstrap.scm` — Guix entrypoints.
  - `configs/` — mutable app configs symlinked into `$HOME` by `snabb desktop/stow-home`.
  - `bin/` & `lib/` — operational `snabb` scripts and shared Clojure libraries (`stale`, `doctor`, `checkouts`, `updates`, `view`, `jj-tidy`, `disk-prune`, `builder-prebuild`, …).
  - `build/` — checks (`checks/checks.edn`, `lint.bb`, `affected.bb`), switch orchestration (`switch/switch.bb`), Chrome extensions, test suites, and desktop tools.
  - `pi/` — Pi agent configuration and extensions.
- `manifests/` — standalone `guix shell` manifests (e.g. Zig perf tooling).
- [`docs/index.html`](docs/index.html) — browsable index of architecture guides, explainers, and archived notes.
- `local/` — machine-private and gitignored (firmware, credentials, keys, backups; never committed).

## Common commands

```sh
make help        # list every workflow
make lint        # fast checks: Scheme compile + exports, parinfer, snabb-only, stow, docs/Makefile sync
make test        # lint + checks.edn rules covering files changed in @ (REV=@- for last commit)
make verify      # test + slow/live checks
make status      # what runs stale after a change, and how to refresh it
make refresh     # run all safe unattended refreshes (configs, services, scripts)
make doctor      # check stale state, services, disk, core dumps, workspaces, checks drift, obs alerts (FIX=1 fixes safe ones)
make home        # build, verify Shepherd, activate Guix Home (no sudo; survives reboot), stow & refresh
make switch      # snapshot, build, check, and activate changed system/Home (sudo only if system changed)
make system      # build and activate system only
make build       # build without activating (NAME=home|brygga|oilfm|pi-sci|pierre-diff-ansi|varv-web-highlights; DRY=1; REPRO=1)
make pull        # update user Guix profile from channels.scm
make gc          # prune old generations (GC_AGE=2w, GC_KEEP=10), rewrite boot menu, collect garbage (DRY=1 previews)
make prebuild    # push @ to the remote builder and prebuild system, Home, and pull
make builder     # Hetzner remote builder (ACTION=check|deploy|create)
```

## Notes

- Version control uses **Jujutsu (`jj`)**, not raw `git`.
- Scripts are written in `snabb` (`#!/usr/bin/env snabb`); see [`AGENTS.md`](AGENTS.md) for contributor and agent conventions.
