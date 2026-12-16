---
name: guix
description: Help with GNU Guix package management, channels, system configuration, services, Scheme, and troubleshooting.
---

# GNU Guix

Primary docs: [Guix manual](https://guix.gnu.org/manual/devel/en/guix.html), [cookbook](https://guix.gnu.org/cookbook/en/guix-cookbook.html), and version-matched offline Info manuals ([`references.md`](references.md)).

- Check `guix --version` and `channels.scm`; the devel manual may differ from the pinned commit.
- Pulled Guix sources: `~/.config/guix/current/share/guile/site/3.0/` (ignore other commits in `~/.cache/guix/checkouts/`). Asahi support lives in `modules/engstrand/asahi/` (no external Asahi channel).
- Fast config/folded-service check (~1s): `HOME=/var/empty guix repl -L modules -- desktop/system-facts.scm` or `make lint`. Use `make build` (`NAME=home`) only when store outputs are needed. Unfolded `operating-system-services` misses service extensions.
- Evaluate `modules/` with the pulled Guix (`guix repl -L modules ...`).
- Default to read-only/dry-run commands; never run `guix system reconfigure` or `init` unless asked.
