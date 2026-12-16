---
name: guix
description: Help with GNU Guix package management, channels, system configuration, services, Scheme, and troubleshooting.
---

# GNU Guix

Use the [GNU Guix System manual](https://guix.gnu.org/manual/devel/en/guix.html) and [cookbook](https://guix.gnu.org/cookbook/en/guix-cookbook.html) as primary references. For offline documentation that matches the pulled Guix, see [`references.md`](references.md), which shows how to search and read the installed Info manuals.

## Guidance

- Check `guix --version` and the configured channels before relying on version-sensitive commands, APIs, or documentation. The development manual may differ from the pinned Guix commit in `channels.scm`.
- Read Guix sources for the pulled commit under `~/.config/guix/current/share/guile/site/3.0/` (for example `gnu/services/linux.scm`). The hashed directories in `~/.cache/guix/checkouts/` may hold other commits. Asahi kernel, firmware, sound, and hardware support live in this repository under `modules/engstrand/asahi/` (there is no external Asahi channel).
- Verify system configuration and folded service values quickly (about a second) with `HOME=/var/empty guix repl -L modules -- desktop/system-facts.scm` or `make lint`. Run `make build` (or `make build NAME=home`) only when you need built store outputs. Values read from `operating-system-services` before folding miss extensions from other services.
- This repository's Guix Scheme modules are in `modules/`. Evaluate them with the pulled Guix commit from `channels.scm` (`guix repl -L modules ...`); do not assume a generic Guix environment has the same packages or module versions.
- Prefer read-only or dry-run commands when inspecting configurations. Do not run system-changing commands such as `guix system reconfigure` or `guix system init` unless explicitly requested.
- When troubleshooting, inspect the relevant configuration and command output, then consult the matching manual or cookbook section before proposing changes.
