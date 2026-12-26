# agents-gw

The laptop's end of the iPhone Agents app: one single-threaded Zig process on Tailscale UDP port 8449 that speaks AMP/1. It pushes the terminal, inbox, transcripts and jj changes as they happen; no HTTP, and no JSON or base64 around keystrokes and screens.

## Commands
- `agents-gw keygen [--host NAME] [--port N]` makes the laptop's key once and prints the pairing URI for the phone.
- `agents-gw pair NAME PHONE-KEY [APPROVAL-KEY]` pins a phone by the keys its System page shows. `APPROVAL-KEY` signs biogate answers. Run `herd restart agents-gw` afterwards.
- `agents-gw keygen --phone NAME` makes the phone's key here instead and prints its secret in the URI, once.
- `agents-gw serve [--bind A.B.C.D] [--port N]`; `AGENTS_GW_PORT` also sets the port. Only pinned phones get an answer of any kind.
- `agents-gw paired` exits 0 once `serve` can start. Until there are a laptop key and a pinned phone, both exit 78 and say what to run. The Shepherd service asks it first, and stays stopped instead of respawning.
- `agents-gw status` prints JSON: port, uptime, helper, and for each phone whether it is live, its RTT, pane and retransmits.

Keys are in `~/.config/agents-gw` (`AGENTS_GW_CONFIG`): `server.key`, and `phones` with one `KEY APPROVAL-KEY-or-dash NAME` a line. `KAJ_SOCK` names another Kaj socket, `AGENTS_GW_ROOT` the guix checkout whose varv the helper runs, `AGENTS_GW_HELPER` another helper.

## Parts
- `malm/amp_session.malm`: the proved session core: who may speak, replay, migration, the two-frame window, stream offsets and the command ring. `specs/malm/amp_session.edn` lists what is proved.
- `src/amp.zig` bytes, `transport.zig` reliable streams, `screen.zig` terminal frames, `peer.zig` one phone's session, `gateway.zig` the epoll loop.
- `src/bridges/kaj.zig`: one connection per watched pane, on which Kaj pushes, and one per question.
- `src/bridges/helper.clj`: everything varv already knows (inbox, decisions, sessions, jj, docs, heavy, machine, biogate). It calls varv's web handler in process, so varv's rules, such as which working copies jj may rewrite, hold here without a second copy. It runs only while a phone was heard in the last ten minutes, and is a separate process of a few hundred MB; the daemon stays under 5 MB.
- `src/follow.zig`: what each phone follows, and which pushes are owed to it.
- `src/client.zig`: the phone's end, for the tests.

The gateway and helper talk over two pipes in AMP/1 application frames. `req_id` is the gateway's ticket; 0 is a push to every phone, and from the gateway a request to be answered with pushes. The gateway sends those for what a phone followed (`src/follow.zig`) and may have missed: after silence, a full queue, a new helper, or a resuming HELLO whose `resume_inbox_rev` is old. Three types exist only there: `0xF0` watch this directory, `0xF1` stop, `0xF2` it changed.

## The wire
`../agents-ios/docs/amp1-wire-contract.md` says what every byte and JSON field means. `src/golden_test.zig` and the app's `WireTests.swift` read the same golden file, which `../agents-ios/tools/check_contract.py` lays out from the contract.

## Limits
- After HELLO, `conn_id` is what proves a packet: the contract has no MAC per packet. Anyone who can read the traffic could forge packets, so serve only inside Tailscale.
- A command runs at most once while the daemon lives. The ring of command ids is in memory, so a restart forgets it.
- Biogate takes denials from the phone, but has no route yet for a signed approval.
- Typing needs a Kaj that knows `KAJ_INPUT_WITH_SEQ`.

## Checks
`desktop/bin/bazel-runner test --config=fast //projects/agents-gw/...` proves the core and runs the simulation (400 seeds of loss, reorder, duplication, migration and restarts; replay one with `AMP_SIM_SEED`), the wire vectors and a loopback test of the real daemon. Without Bazel: `zig build test -Dmalm=../malm/bin/malm`.
