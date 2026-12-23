# varv-netem

Hegel property tests for `varv.super` and `varv.web` under network impairment, restarts, and stalls, isolated inside `unshare -rn` against a stubbed `controller.bb` (`$VARV_CHECKOUT`, else `~/projects/varv`).

## Run

    snabb run.bb self-test
    snabb run.bb --cases 40 -k mail
    snabb run.bb repro repros/busy-view-blocks-commits.json --times 3
    unshare -rn sh -c 'ip link set lo up && PYTHONPATH=.:../netem ~/.cache/netem/venv/bin/python -m varv_netem.probes view50'

Shrunk failures go to `$VARV_NETEM_OUT/<name>.json` (default `/tmp/varv-netem-out`).

## Files

- `controller.bb` — throwaway controller with stubbed launch/sessions and inspect port
- `varv_netem/world.py` — controller process, EDN/HTTP/SSE clients, `FakeSession`, `FakeView`
- `varv_netem/actions.py` — actions, heal, invariant checks
- `varv_netem/links.py` — `BoundedShaper` (backpressure) and `TcpLink` (it on loopback TCP)
- `varv_netem/edn.py` — minimal EDN codec
- `varv_netem/probes.py` — deterministic probes
- `varv_netem/repro.py` — case replayer
- `test_varv_netem.py` — Hegel properties
