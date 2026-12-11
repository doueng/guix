# varv-netem

Property tests for the varv super-agent harness (the controller, its outbox
and mail delivery, the website and its stream) under network impairment,
restarts and stalls (T325). Hegel (hegel.dev, Python client `hegeltest`) draws
a list of actions; the harness plays them against a fresh throwaway controller,
heals the network and checks that

- the controller never exited on its own and logged no errors,
- the state breaks none of super.qnt's invariants
  (`varv.super-property-test/violations`),
- every outbox row to a live session is acked and was delivered, and every
  message reached its session once (exactly once in effect),
- a command the client saw succeed is in the state, and a retried one is there
  once (no duplicate threads, steers, says or phone messages),
- each phone client's view equals the controller's, and a command answers
  within 2 s once healed,
- nothing is left in flight, no stream outlives its client, and no Inbox view
  is forgotten.

Hegel shrinks each failure and writes it to `$VARV_NETEM_OUT/<name>.json`
(default /tmp/varv-netem-out), which `repro` replays. `repros/` keeps the
minimal cases behind docs/varv-netem.html; `varv_netem/probes.py` measures what a
random search reaches slowly (restart windows, stalled connections, a frozen
controller, a busy Inbox view).

## Run

    bb run.bb self-test                    # 2 cases of test_smoke, about 10 s
    bb run.bb --cases 40 -k mail           # one property
    bb run.bb repro repros/busy-view-blocks-commits.json --times 3
    unshare -rn sh -c 'ip link set lo up && PYTHONPATH=.:../netem:../rex-netem ~/.cache/netem/venv/bin/python -m varv_netem.probes view50'

## Isolation

Everything runs in `unshare -rn`: a fresh user and network namespace, so the
person's controller, its loopback port and every other loopback service are
out of reach. Each case gets a scratch root under /tmp with its own HOME,
XDG dirs and XDG_RUNTIME_DIR, and the environment is scrubbed of VARV_*, WF_*,
DBUS and terminal variables. `controller.bb` starts the real
`varv.super/start!` and `varv.web/serve!` from varv's checkout
(`$VARV_CHECKOUT`, else ~/projects/varv) on that root with a launch
that opens no session and runs no jj, wf or Emacs (the tests' stub launch), a
sessions io that ends and kills nothing, no notifications and no Router
management. No model is called: a FakeSession plays each Worker's and the
Router's session by taking and acking mailbox files, and the Worker's own
commands come from the harness with its token. One controller runs at a time;
a case takes 1 to 20 s.

## Links

The controller's EDN command socket (ctl, what the CLI, Router, Workers and
views use) and the website (web, what the phone reaches through tailscale
serve) each sit behind a `TcpLink`: rex-netem's `BoundedShaper` on loopback TCP,
with netem's profiles. On top it partitions, resets, loses a share of
replies after the request went through (`flaky`), refuses while the
controller is down, and can hold a client's connection open unread after the
client vanished. Kernel netem is not wired up (the Asahi kernel lacks it).

## Files

- `controller.bb`: the throwaway controller and its inspect port.
- `varv_netem/world.py`: the controller process, the EDN and HTTP clients,
  FakeSession, the SSE client that acts as the phone page, FakeView.
- `varv_netem/actions.py`: actions, heal and the invariant checks, case dump
  and load.
- `varv_netem/links.py`: the TCP links. `varv_netem/edn.py`: just enough EDN.
- `varv_netem/probes.py`: the deterministic probes. `varv_netem/repro.py`: replay.
- `test_varv_netem.py`: the Hegel properties.
