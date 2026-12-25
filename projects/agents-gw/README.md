# agents-gw

The laptop's end of the iPhone Agents app: one single-threaded Zig process on Tailscale UDP port 8449 that speaks AMP/1. It pushes the terminal, inbox, transcripts and jj changes as they happen; no HTTP, and no JSON or base64 around keystrokes and screens.

## Commands
- `agents-gw keygen [--host NAME] [--port N]` makes the laptop's key once and prints the pairing URI for the phone.
- `agents-gw pair NAME PHONE-KEY [APPROVAL-KEY]` pins a phone by the keys its System page shows. `APPROVAL-KEY` signs biogate answers. Restart the daemon afterwards.
- `agents-gw keygen --phone NAME` makes the phone's key here instead and prints its secret in the URI, once.
- `agents-gw serve [--bind A.B.C.D] [--port N]`; `AGENTS_GW_PORT` also sets the port. Only pinned phones get an answer of any kind.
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

## What the wire contract leaves open
- HELLO and WELCOME signatures cover the payload fields before `sig`.
- A HELLO must be newer than the last one and than the daemon's start. The phone sends another when no WELCOME comes.
- The header `conn_id` of a HELLO resumes that session; anything else starts one with empty streams.
- Bit i of a SACK bitmap covers bytes `[cum + 1175 i, cum + 1175 (i + 1))` and is set only when all of them are held.
- `STREAM_DATA` with the LZ4 flag is dropped. Compression is per application frame, as a raw LZ4 block after which nothing says the unpacked size; the limit is 16 MiB.
- `frag_gen` counts frames built, not pane generations. TERM_ACK carries the `gen` of the frame's header.
- A biogate approval signs `agents-biogate-v1`, `approve`, id, nonce, host and command, each behind its u32 length.
- `SESSION_SEND` names its images' sizes; the bytes follow on stream 2 in that order.

## Limits
- After HELLO, `conn_id` is what proves a packet: the contract has no MAC per packet. Anyone who can read the traffic could forge packets, so serve only inside Tailscale.
- A command runs at most once while the daemon lives. The ring of command ids is in memory, so a restart forgets it.
- Biogate takes denials from the phone, but has no route yet for a signed approval.
- Typing needs a Kaj that knows `KAJ_INPUT_WITH_SEQ`.

## Checks
`desktop/bin/bazel-runner test --config=fast //projects/agents-gw/...` proves the core and runs the simulation (400 seeds of loss, reorder, duplication, migration and restarts; replay one with `AMP_SIM_SEED`), the wire vectors and a loopback test of the real daemon. Without Bazel: `zig build test -Dmalm=../malm/bin/malm`.
