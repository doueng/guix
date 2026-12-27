# Guix

GNU Guix System & Home config for M1 MacBook Air (Asahi), internal Btrfs root/ESP (macOS kept for recovery).

## Layout

- [`Makefile`](Makefile) — workflows (`make help`, [`docs/make-commands.html`](docs/make-commands.html))
- [`channels.scm`](channels.scm) — pinned Guix commit (`make pull`)
- [`checkouts.lock`](checkouts.lock) — pinned sibling repos (`desktop/bin/checkouts`)
- `modules/engstrand/` — Scheme: `topology.scm`, `asahi/`, `build/`, `services/`, `packages/`, `features/`, `system/`, `config.scm` (`%familiar-os`, `%familiar-home`)
- `desktop/` — Guix entrypoints (`*.scm`), stowed configs (`configs/`, via `snabb desktop/stow-home`), `snabb` tools (`bin/`, `lib/`), checks/builders/extensions (`build/`), Pi config (`pi/`)
- `manifests/` — `guix shell` manifests
- [`docs/index.html`](docs/index.html) — curated human-facing HTML guides, evergreen explainers & architecture designs (`snabb desktop/build/docs/index.bb`; one-off thread reports live in workflow `evidence/` or `/tmp/`)
- `local/` — private, gitignored (firmware, credentials, keys, backups)

## Commands

```sh
make help        # list all targets
make lint        # Scheme compile, parinfer, snabb-only, stow, docs/Makefile sync
make test        # lint + affected checks.edn rules in @ (REV=@-, ONLY=, LIST=1)
make verify      # test + slow/live checks
make status      # stale components & refresh commands
make refresh     # safe unattended refreshes
make doctor      # stale state, services, disk, cores, workspaces, drift, obs (FIX=1)
make home        # build, verify Shepherd, activate Guix Home (no sudo), stow & refresh
make switch      # build, check, activate changed system/Home (sudo only if system changed)
                 # on a terminal, builds draw a live view (docs/bygg.html): VERBOSE=1 adds the log, PLAIN=1 turns it off
make system      # build & activate system only
make build       # build without activating (NAME=home|oilfm|pi-sci|pierre-diff-ansi|varv-web-highlights; DRY=1; REPRO=1)
make pull        # update Guix profile from channels.scm
make gc          # prune generations (GC_AGE=2w, GC_KEEP=10), rewrite boot menu, gc (DRY=1)
make prebuild    # push @ to remote builder & prebuild
make builder     # Hetzner builder (ACTION=check|deploy|create)
```

VCS: `jj` (not `git`). Scripts: `#!/usr/bin/env snabb`. Conventions: [`AGENTS.md`](AGENTS.md).
