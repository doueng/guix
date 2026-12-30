# varv-netem

Hegel property tests for `varv.super` and `varv.web` under network impairment, restarts, and stalls, isolated inside `unshare -rn` against a stubbed `controller.bb` (`$VARV_CHECKOUT`, e.g. `~/guix/projects/varv`; defaults to `~/projects/varv`).

## Run

    snabb run.bb self-test
    snabb run.bb --cases 40 -k mail [--out DIR] [--keep]
    snabb run.bb repro repros/busy-view-blocks-commits.json --times 3
    unshare -rn sh -c 'ip link set lo up && PYTHONPATH=.:../netem ~/.cache/netem/venv/bin/python -m varv_netem.probes view50'

Shrunk failures go to `$VARV_NETEM_OUT/<name>.json` (default `/tmp/varv-netem-out`). Run `self-test` once to bootstrap `~/.cache/netem/venv` before calling probes directly.

## Files

- `controller.bb` — throwaway controller with stubbed launch/sessions and inspect port
- `varv_netem/{world,actions,links,edn,probes,repro}.py` — controller/SSE/HTTP harness, backpressure shaper, EDN codec, probes, replayer
- `test_varv_netem.py`, `repros/` — Hegel properties and saved regressions
