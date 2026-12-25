# AMP/1 & SGTG v2 Phone Wire Contract (Frozen v1)

`tools/check_contract.py` lays out golden packets, frames, ACKs and a Biogate approval from this text. `agents-gw`'s `golden_test.zig` and the app's `WireTests.swift` are both tested against that one file.

Shared byte-level contract between:
1. `projects/virke/src/sgtg2.zig` & `projects/kaj/`
2. `projects/agents-gw/` (Zig laptop edge gateway on Tailscale UDP `:8449`)
3. `projects/agents-ios/` (Native Swift + Metal iPhone app)

All multi-byte integers are **little-endian**.

---

## 1. SGTG v2 `PhoneDeltaHeader` (Exact 22 Bytes — Zero Overhead Extension)

Matches `projects/virke/src/sgtg2.zig` (`@sizeOf(PhoneDeltaHeader) == 22`):

| Offset | Size | Field | Description |
|---:|---:|---|---|
| 0 | 2 | `pane_id: u16` | Kaj pane identifier |
| 2 | 8 | `gen: u64` | Monotonic frame generation (`align(1)`) |
| 10 | 2 | `cols: u16` | Grid columns |
| 12 | 2 | `rows: u16` | Grid rows |
| 14 | 2 | `cursor_x: i16` | Cursor column (0-based) |
| 16 | 2 | `cursor_y: i16` | Cursor row (0-based) |
| 18 | 1 | `flags: u8` | Bitmask (see below) |
| 19 | 1 | `app_kind: u8` | **Repurposed from `_pad`!** Foreground app classifier |
| 20 | 2 | `changed_rows: u16` | Number of RLE `RowDelta` records following header |

### `flags: u8`
- `bit 0 (0x01)`: `PHONE_FLAG_KEYFRAME` — full grid replacement
- `bit 1 (0x02)`: `PHONE_FLAG_CURSOR_VIS` — cursor visible
- `bit 2 (0x04)`: `PHONE_FLAG_DEFLATE` — payload after header is compressed (LZ4 block in AMP/1)
- `bit 3 (0x08)`: `PHONE_FLAG_HAS_STRUCTURED_VAL` — `skal` structured table available for this pane
- `bit 4 (0x10)`: `PHONE_FLAG_ALT_SCREEN` — alternate screen active (TUI mode: `agy`, `tern`, `jjui`, `nvim`)
- `bit 5 (0x20)`: `PHONE_FLAG_PREDICT_ECHO_OK` — PTY has `ICANON | ECHO` and not alt-screen (safe for <8ms client predictive echo)

### `app_kind: u8` (`AppKind`)
| Value | Name | Foreground Match Rule (`osc7577` first, then `/proc/<pgrp>/comm` & `argv[0]`) |
|---:|---|---|
| `0` | `unknown` | Unclassified / fallback |
| `1` | `skal` | `skal` |
| `2` | `agy` | `agy`, `antigravity` |
| `3` | `claude` | `claude`, `claude-code` |
| `4` | `pi` | `pi`, `pi-sci` |
| `5` | `tern` | `tern` |
| `6` | `jjui` | `jjui` |
| `7` | `varv` | `varv` |
| `8` | `nvim` | `nvim`, `vim`, `vi` |
| `9` | `shell` | `bash`, `zsh`, `fish`, `sh`, `dash` |
| `10` | `build` | `make`, `guix`, `bazel`, `zig`, `cargo`, `ninja` |

### `RowDelta` Record (unchanged from `sgtg2.zig`)
- `row_idx: u16`, `run_count: u16`
- Repeated `run_count` times: `fg_rgba: u32`, `bg_rgba: u32`, `attrs: u16`, `text_len: u16`, `utf8[text_len]`

### `KajOp.phone_input` (`0x0303`) Payload Extension (Backwards-Compatible)
- `MsgHeader` is 16 bytes (`magic: u16`, `opcode: u16`, `payload_len: u32`, `req_id: u64`).
- Existing raw bytes still work when `MsgHeader.req_id == 0`.
- When `MsgHeader.req_id & 1 != 0` (`KAJ_INPUT_WITH_SEQ`): payload begins with `[pane_id: u16][input_seq: u32][input_flags: u8 (bit0=bracketed_paste)][len: u16][bytes...]`.
- `input_seq` starts at `1` (never `0`). A packet with `input_seq <= last_input_seq` is treated as a retransmit and is NOT typed into the PTY again; `pane_id` must match the subscribed pane or it is dropped and not confirmed.
- Kaj stores `last_input_seq: u32` per `PhoneClient` (verified monotonic in `phone_sync.malm`) and stamps it in `KajOp.phone_delta` `MsgHeader.req_id` (lower 32 bits) so `agents-gw` forwards `last_input_seq_applied` in every `AMP/1` Term datagram.

---

## 2. `AMP/1` UDP Packet Framing (`Tailscale UDP :8449`)

Every UDP packet starts with a **16-byte fixed packet header**:

| Offset | Size | Field | Description |
|---:|---:|---|---|
| 0 | 2 | `magic: u16` | `0x414D` (`"AM"`) |
| 2 | 1 | `version: u8` | `1` |
| 3 | 1 | `pkt_type: u8` | Packet class (see below) |
| 4 | 8 | `conn_id: u64` | Connection ID (enables 0ms Wi-Fi ↔ 5G connection migration!) |
| 12 | 4 | `pkt_seq: u32` | Per-direction monotonic packet counter |

### Packet Types (`pkt_type: u8`)

#### Handshake & Auth (0-RTT + Pinned Ed25519 Peer Key)
- `0x01` **`HELLO`** (Client → Server): `[client_ed25519_pub: 32B][timestamp_ms: u64][client_nonce: 16B][sig_ed25519: 64B][resume_inbox_rev: u64][resume_pane_id: u16][resume_pane_gen: u64]`
- `0x02` **`WELCOME`** (Server → Client): `[server_ed25519_pub: 32B][assigned_conn_id: u64][echo_client_nonce: 16B][sig_ed25519: 64B][server_time_ms: u64]`
  - **Signed bytes.** Each signature covers its own payload up to `sig_ed25519`: the 56 bytes key, timestamp or connection id, nonce. No packet header and no resume fields.
  - **Replay.** The laptop takes a `HELLO` only when `timestamp_ms` is within 60 s of its own clock, and later than its own start and than the last one it took from this key. It answers an exact copy of that last one with the same `WELCOME` and changes nothing. The phone signs a new `HELLO` for each retry, and takes a `WELCOME` only when it echoes the nonce of the last one.
  - **Resume.** The phone puts the `conn_id` it had in the packet header of its `HELLO`, or `0`. A `WELCOME` with that same `assigned_conn_id` continues the session: stream offsets, `pkt_seq` and unacknowledged data stand. Any other id starts a session, with every stream at offset 0 on both sides.
- `0x03` **`PING`** / `0x04` **`PONG`**: `[send_ts_us: u64]` (drives live `4ms` RTT indicator in masthead!)

#### Unreliable Term Datagrams (Zero Head-of-Line Blocking)
- `0x10` **`TERM_INPUT`** (Client → Server): `[pane_id: u16][input_seq: u32][input_flags: u8][byte_len: u16][bytes...]`
- `0x11` **`TERM_ACK`** (Client → Server): `[pane_id: u16][ack_gen: u64]`
- `0x12` **`TERM_DELTA`** (Server → Client): `[last_input_seq_applied: u32][raw PhoneDeltaHeader (22B) + RLE RowDeltas]` (if MTU exceeded, fragmented via `0x13` `TERM_DELTA_FRAG`: `[frag_gen: u64][frag_idx: u8][frag_total: u8][chunk...]`)
  - The chunks of one `frag_gen` join, in `frag_idx` order, into a whole `TERM_DELTA` payload, `last_input_seq_applied` included.
  - `frag_gen` counts the frames the laptop built on this connection. It is not a pane generation: one generation can be built twice, as a delta and then as a keyframe. `ack_gen` is the `gen` in the frame's `PhoneDeltaHeader`, never a `frag_gen`.
- `0x14` **`TERM_SUB`** (Client → Server): `[pane_id: u16][flags: u8 (bit0=want_keyframe)]`

#### Reliable Multiplexed Streams (Lightweight SACK over UDP)
- `0x20` **`STREAM_DATA`**: `[stream_id: u16][stream_offset: u32][data_flags: u8 (always 0)][payload_len: u16][payload...]`
- `0x21` **`STREAM_ACK`**: `[stream_id: u16][cum_ack_offset: u32][sack_bitmap: u64]` (64-segment selective ACK window)
  - A segment is **1175 bytes**, the most payload one `STREAM_DATA` holds in a 1200-byte packet. Bit `i` covers the stream bytes `[cum + 1175 i, cum + 1175 (i + 1))` and is set only when all of them are held. Offsets need not fall on segment boundaries.
  - Bit 1 of `data_flags` was an LZ4 flag. A packet that sets it is dropped, since a compressed payload has no defined offsets. Compression is per application frame.

### Stream IDs (Fixed Well-Known Channels)
- `stream_id = 0`: **Control & Inbox Sync** (`InboxSnapshot`, `InboxPatch`, `ThreadFull`, `DecideCmd`, `DecideAck`, `RouterSay`, `KajStatus`, `KajCtl`)
- `stream_id = 1`: **Transcripts, jj & Docs** (`SessionList`, `TranscriptChunk`, `JjLog`, `JjChange`, `JjDiffChunk`, `JjPlan`, `JjRun`, `DocsList`, `DocContent`, `TermHistory`, `SkalTable`)
- `stream_id = 2`: **Binary Media Upload** (raw HEIC/JPEG image attachments — zero base64)
  - No application frames here: the pictures' bytes, back to back. Each `SESSION_SEND` on stream 1 claims the next `images[0].bytes`, `images[1].bytes`, … of them, so pictures go in the order of the messages that name them. The two streams may arrive in either order. A message takes at most 32 MiB.
- `stream_id = 3`: **System & Biogate Push** (`HeavySnap`, `HeavyCmd`, `MachineState`, `MachineReboot`, `BiogateChallenge`, `BiogateResponse`)

### Application Frame Header (Inside Stream Payloads — 8 Bytes)
| Offset | Size | Field | Description |
|---:|---:|---|---|
| 0 | 1 | `msg_type: u8` | Message opcode (see below) |
| 1 | 1 | `msg_flags: u8` | `bit0 = compressed (LZ4)`, `bit1 = final_chunk`, `bit2 = error` |
| 2 | 2 | `req_id: u16` | Correlates request/response; `0` for server-initiated push |
| 4 | 4 | `body_len: u32` | Byte length of message body (UTF-8 JSON or compact binary per opcode) |

- **Compression.** With `bit0`, the body on the wire is one raw LZ4 block (no LZ4 frame, no size prefix) and `body_len` is its packed length. A body is at most 16 MiB, both packed and unpacked.
- **Replies.** `req_id` is the request's. `TRANSCRIPT_DELTA`, `KAJ_HISTORY_DATA`, `JJ_DIFF_CHUNK` and `DOC_CHUNK` replies may span frames: join the bodies until `final_chunk`. Any other reply is one frame. `error` ends a reply, with the body `{"error": text}`; a refused `DECIDE_CMD` adds its `cmd_id`.

### Stream Message Opcodes (`msg_type: u8`)
- `0x01` `INBOX_SUB` / `0x02` `INBOX_SNAPSHOT` / `0x03` `INBOX_PATCH`
- `0x04` `THREAD_GET` / `0x05` `THREAD_DATA`
- `0x06` `DECIDE_CMD` (includes `cmd_id` UUID string for idempotency) / `0x07` `DECIDE_ACK`
- `0x08` `ROUTER_SAY` / `0x09` `VENT_CMD` / `0x0A` `FOLLOWUP_CMD`
- `0x10` `SESSIONS_LIST` / `0x11` `TRANSCRIPT_GET` / `0x12` `TRANSCRIPT_DELTA` / `0x13` `SESSION_SEND`
- `0x20` `KAJ_STATUS` / `0x21` `KAJ_CTL` / `0x22` `KAJ_HISTORY_GET` / `0x23` `KAJ_HISTORY_DATA` / `0x24` `KAJ_TABLE_DATA`
- `0x30` `JJ_REPOS` / `0x31` `JJ_LOG` / `0x32` `JJ_CHANGE` / `0x33` `JJ_DIFF_CHUNK` / `0x34` `JJ_OPLOG` / `0x35` `JJ_PLAN` / `0x36` `JJ_RUN`
- `0x40` `DOCS_LIST` / `0x41` `DOC_GET` / `0x42` `DOC_CHUNK`
- `0x50` `HEAVY_SNAP` / `0x51` `HEAVY_CMD` / `0x52` `MACHINE_GET` / `0x53` `MACHINE_REBOOT`
- `0x60` `BIOGATE_CHALLENGE` / `0x61` `BIOGATE_RESPONSE`

### Message Bodies
UTF-8 JSON, but for `JJ_DIFF_CHUNK` replies (the diff's text) and `DOC_CHUNK` (the page's HTML). An empty body is `{}`. `?` marks a field that may be missing. Readers ignore fields they do not know. A request with `cmd_id` runs at most once per id. A reply has its request's opcode unless the table names another.

| Request | Fields | Reply |
|---|---|---|
| `INBOX_SUB` | `rev` | `INBOX_SNAPSHOT` `{rev, threads, vents, followups}`, always whole |
| `THREAD_GET` | `id` | `THREAD_DATA`: utkik's thread |
| `DECIDE_CMD` on a card | `cmd_id, thread, card, version, action, option?, text?, until?` | `DECIDE_ACK` `{cmd_id, ok}` |
| `DECIDE_CMD` on a thread | `cmd_id, thread, action` (`read`, `archive`) | the same |
| `ROUTER_SAY` | `cmd_id, text` | varv's answer |
| `VENT_CMD` | `cmd_id, id, verb` (`close`, `followup`) | varv's answer |
| `FOLLOWUP_CMD` | `cmd_id, id, verb` (`accept`, `defer`, `dismiss`) | varv's answer |
| `SESSIONS_LIST` | | `[{id, title, project, busy}]` |
| `TRANSCRIPT_GET` | `id, from` (first index wanted, 0 for the last page) | `TRANSCRIPT_DELTA` `{id, total, busy, messages}` |
| `SESSION_SEND` | `cmd_id, id, text, images: [{bytes, type}]` | varv's answer |
| `KAJ_STATUS` | | `{active, tabs: [{id, title}]}`, where `active` is a tab's `id` or null |
| `KAJ_CTL` | `op` (`new-tab`, `close-tab`, `select-tab`), `arg?` (a tab's `id`) | as `KAJ_STATUS` |
| `KAJ_HISTORY_GET` | `pane, lines` | `KAJ_HISTORY_DATA` `{ok, lines?, error?}`, oldest line first |
| `KAJ_TABLE_DATA` | `pane` | skal's table |
| `JJ_REPOS` | | `{repos: [{name, path}], default}` |
| `JJ_LOG` | `repo, revset, from, limit` | `{rows, from, limit, more}` |
| `JJ_CHANGE` | `repo, commit` | the commit with `description` and `files: [{path, status, added, removed}]` |
| `JJ_DIFF_CHUNK` | `repo, commit, path` | text |
| `JJ_OPLOG` | `repo` | `{ops: [{id, time, description}]}` |
| `JJ_PLAN` | `repo, op, rev?, onto?, mode?` | `{argv, warnings, refused?}` |
| `JJ_RUN` | as `JJ_PLAN`, and `cmd_id` | varv's answer |
| `DOCS_LIST` | | `[{path, title, description, thread, modified}]` |
| `DOC_GET` | `path` | `DOC_CHUNK`: HTML |
| `HEAVY_SNAP` | | `{now, places: [{place, label, running, waiting}], mem-available-mb, builder}` |
| `HEAVY_CMD` | `cmd_id, verb` (`stop`, `first`, `cancel`), `id, place` | varv's answer |
| `MACHINE_GET` | | `{boot-id, booted-at, can-reboot}`, `booted-at` in seconds |
| `MACHINE_REBOOT` | `boot-id` | varv's answer |
| `BIOGATE_RESPONSE` | `id, approve, signature` | `{ok}` |

- **`INBOX_PATCH`** `{from, rev, threads, gone, order, vents?, followups?}` turns the inbox at `from` into the one at `rev`: `threads` are the changed rows, `gone` the ids removed, `order` every id in order.
- An inbox thread is `{id, source, handle, title, updated-at, unread, bucket, preview, cards}`. A card's `action` is `approve`, `pick`, `answer`, `send`, `discard`, `accept`, `defer` or `dismiss`. `pick` counts `option` from 1.
- A transcript message is `{i, role, text, calls: [{id, name, code}]}`, or `{i, role: "tool", text, call}` for the result of `call`.
- **`builder`** is `{load, disk, error, age-s}`. `load` is Guix's text, such as `"0.12"`, not a number.
- Pushes have `req_id` 0: `INBOX_SNAPSHOT`, `INBOX_PATCH`, `TRANSCRIPT_DELTA`, `BIOGATE_CHALLENGE`, and `JJ_OPLOG` `{repo, changed: true}` when a repo has a new operation.

### Biogate Signature
- `BIOGATE_CHALLENGE` is `{id, command, nonce, host, expires}`: all text but `expires`, a wall clock in ms.
- The signed bytes are six UTF-8 fields, each behind its length in bytes as a `u32`: `agents-biogate-v1`, then `approve` or `deny`, `id`, `nonce`, `host`, `command`.
- `signature` is the Ed25519 signature over them as 128 hex digits. The laptop checks it for approvals. A denial needs only the session.
