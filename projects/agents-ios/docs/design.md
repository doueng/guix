# Agents for iPhone — Complete Design, Protocol & Roofline Architecture

> The design as it was agreed before the build. Where it and [`amp1-wire-contract.md`](amp1-wire-contract.md) disagree about the wire (QUIC, CBOR, Zstd, the opcodes in 5.3), the contract is what `agents-gw` and the app speak. The screen prototypes were not kept.

> [!IMPORTANT]
> **Target:** Personal, ultra-custom native iOS 26 iPhone rewrite of the `Agents` phone PWA ([`projects/varv/src/varv/web/`](../../varv/src/varv/web/)), built for one user interacting with this Asahi M1 Guix laptop (`varv`, `utkik`, `kaj`, `jj`, `docs`, `heavy`, `machine`, `biogate`).
> **Visual theme:** Financial Times editorial paper (`#fff1e5`) fused with Apple iOS 26 Liquid Glass strictly on floating functional chrome — every screen run through **MagicPath Juice 1 (`juice/juice-1`)** on OpenRouter.
> **Engineering bias:** Zero heavy frameworks. Custom Swift + UIKit + Metal 3/4 + CoreText + `Network.framework` QUIC + `mmap` snapshot + a tiny Zig edge gateway (`agents-gw`) speaking a bespoke binary multiplexed protocol (`AMP/1`).

---

## 1. Second Brain Context & Design Canon

Every design and performance decision below draws directly from your second brain (`brain`) and existing laptop architecture:

| Source (Second Brain / Repo) | Key Principle Applied to Agents iOS |
|---|---|
| **Rauno Freiberg** — *Invisible Details of Interaction Design* (Item `#2508`) | Subtle physical honesty: velocity-preserving gesture handoff, optical alignment of monospace IDs with serif headlines, 4ms CoreHaptics micro-ticks, zero dead tap states. |
| **Emil Kowalski** — *You Don't Need Animations* & *7 Practical Animation Tips* (Item `#2508`) | **0 ms instant transitions** on high-frequency actions tapped 100×/day (tab switches, Kaj pane switches, filter chips, key grid). Spring physics reserved strictly for continuous finger-tracked gestures (swipe session, drag sheet, Undo pill). |
| **Apple WWDC** — *Designing Fluid Interfaces* (Item `#2508`) & [`docs/liquid-glass.html`](../../../docs/liquid-glass.html) | Gesture-driven, interruptible springs; Liquid Glass belongs **exclusively to the floating functional layer** (pill dock, detached orb, floating sheets, Undo pill, App Command Dock) with edge lens refraction & specular top-left rim — **never** behind editorial prose or terminal glyphs. |
| **Bret Victor** — *Inventing on Principle* (Item `#2508`) | Immediate causal feedback: live dry-run `jj` argv preview before running, live predictive terminal echo (< 8.3ms), instant inline diffs and benchmark bars. |
| **`@gwevans6`** — *7,000+ AI UI Corrections* (Item `#2562`) | Ruthless restraint: zero eyebrow labels, zero `01`/`02` numbering, zero inline `·` or `|` separators, zero sparkles/glows/pulsing dots, zero nested borders, one dominant element per screen, one filled primary teal CTA per view, full-row hit targets, literal button copy (*"Confirm & Land T842"*, never *"Submit"*). |
| **`@SavannahFeder` & `@astralwave`** — *Decision Compression & Decision Inbox* (Items `#2559`, `#2662`, `#2588`) | Chat scales at $O(n^2)$ human attention; a flat inbox scales at $O(n)$; **Decision Compression** batches similar agent asks (*"3 threads ready to land → Approve all 3"*) to reach $O(\log n)$. |
| **`@rileybrown`** — *Open Loops* (Item `#2518`) | Every screen optimizes for *closing loops*: approve, pick recommended option, undo in 4s, next decision — zero lingering ambiguity. |
| **Edward Tufte** (Item `#1931`) & **John Ousterhout** — *A Philosophy of Software Design* (Item `#1956`) | Maximum data-ink ratio: hairline rules, tabular numerals, inline measured horizontal bars & sparklines (`guix-builder` load/cache) with zero KPI-tile fluff; deep modules with narrow interfaces (`AMP/1`, `KajMetalView`). |
| **`@poteto` & `@ziwenxu_`** — *Game Feel & Latency Vocabulary* (Items `#2713`, `#2697`) | Client-side prediction, server reconciliation, coyote time (4s Undo Pill), input buffering, allocation-free 120Hz frames, p99 frame pacing. |
| **`@_lopopolo`** — *Roofline Engineering* (Item `#2606`), **`@timsoret`** (*DeckardPlayer* `#2654`), **`@ayushagarwal027`** (*zgui* `#2149`), **`@_GauravGosain`** (*~5ms terminal* `#2780`) | Establish the hardware roofline first (Tailscale RTT + 8.33ms ProMotion frame), then delete every layer standing between the PTY/SQLite bytes and the OLED pixels. |
| **`@shuding`** — *Geist Mono Highlight* (Item `#2573`) | Zero-JS syntax coloring on warm paper (OpenType COLRv1 color font or zero-alloc Swift DFA tokenizer). |
| **MagicPath `Juice 1`** (Items `#2416`, `#2636`, `#2698`, OpenRouter `juice/juice-1`) | Every single screen in this design was generated through `juice/juice-1`, rendered at 2× Retina in isolated headless Chrome, and visually critiqued pixel-by-pixel. |

---

## 2. Visual Design System: FT Editorial Paper × iOS 26 Liquid Glass

### 2.1 Strict Two-Layer Surface Model

```
┌─────────────────────────────────────────────────────────────────────────┐
│ LAYER 2 — FLOATING FUNCTIONAL CHROME (Apple iOS 26 Liquid Glass)        │
│ • Bottom 4-tab Pill Dock + Detached Circular Compose Orb                │
│ • Floating Sheets (Term View, jj Rebase Confirm, Biogate Face ID)       │
│ • Context-Aware App Command Dock (above Kaj key grid)                   │
│ • 4s Coyote-Time Undo Pill & Minimal Reader Orbs                        │
│ Material: UIGlassEffect(.regular) warm-tinted #fff8f1 @ 72%,            │
│           1px top-left specular rim catch, subtle edge refraction.      │
├─────────────────────────────────────────────────────────────────────────┤
│ LAYER 1 — OPAQUE EDITORIAL CONTENT (Financial Times Salmon Paper)       │
│ • Newsprint Paper #fff1e5 · Wheat #f2dfce · Ivory Screen #fffaf5        │
│ • Pure White Decision Cards #ffffff · Ink #33302e · Headline #000000    │
│ • Zero blur behind readable text or terminal cells. Maximum contrast.   │
└─────────────────────────────────────────────────────────────────────────┘
```

### 2.2 Canonical Color Tokens

Preserves exact parity with [`projects/varv/src/varv/web/phone.css`](../../varv/src/varv/web/phone.css) while tightening WCAG contrast and adding Liquid Glass optical parameters:

| Token | Hex / Value | Semantic Role |
|---|---|---|
| `paper` | `#FFF1E5` | Primary FT newsprint canvas across all screens |
| `wheat` | `#F2DFCE` | Secondary surface, active list row, code bg, subtle working band |
| `ivory` | `#FFFAF5` | Metal terminal canvas & Tufte code/diff surface |
| `card` | `#FFFFFF` | Structured Decision Cards, text inputs, active keycaps |
| `ink` | `#33302E` | Editorial body prose & default terminal ink (11.8:1 on `ivory`) |
| `black` | `#000000` | Headlines, 1–2px structural rules, 3px Decision Card top bar |
| `muted` | `#66605C` | Metadata, tabular timestamps, inactive icons (5.7:1 on `paper`) |
| `rule` | `#CCC1B7` | Hairline separators (0.5pt @ 3× Retina) |
| `claret` | `#990F3D` | Needs-you dot, unread ID, active filter rule, cursor, `Mod Lock`, destructive |
| `teal` | `#0D7680` | **The** interactive accent: single filled primary CTA, active dock pill, links, `Mod Once` |
| `tealDark` | `#0A5E66` | Pressed state & recommended tag ink |
| `added` / `addedBg` | `#2E6B34` / `#E6F4E2` | Diff additions, green verification |
| `deleted` / `deletedBg` | `#B00020` / `#FBE4E4` | Diff deletions, error banners |
| `glassFill` | `rgba(255,248,241,0.72)` | Warm Liquid Glass floating material over FT paper |
| `glassRim` | `rgba(255,255,255,0.88)` | Top-left directional specular light catch (per [`docs/liquid-glass.html`](../../../docs/liquid-glass.html)) |

### 2.3 Typography Scale

- **Display / Headlines:** **New York** (Apple's optical editorial serif, native on iOS — zero bundle bytes; falls back to Georgia in HTML mocks) — Masthead `28pt Regular`, Article/Thread H1 `24pt Semibold`, List Row Title `17.5pt Regular/Bold`, Decision Question `18pt Semibold`.
- **UI Controls & Metadata:** **SF Pro** — Filter tabs `14pt Semibold`, Buttons `15pt Semibold`, Metadata `13pt Regular` with `.monospacedDigit()` everywhere.
- **Code, Terminal & IDs:** **JetBrains Mono 2.304** (Regular, Bold, Italic, Bold Italic bundled + pre-baked into Metal glyph atlas) — Terminal `9–20pt` (default `13pt`), IDs (`T842`, `U14`, `muvurqol`) `12.5pt Semibold tabular`.

### 2.4 Motion & Tactile Grammar

- **0 ms Instant State Changes** (*You Don't Need Animations*): Switching bottom dock tabs, switching Kaj panes, tapping filter chips, pressing terminal keys, toggling `Ctrl`/`Alt`/`Shift`. No staggered list entrance animations on launch (a real bug caught in Juice 1's `01-inbox.html`!).
- **Interruptible Gesture Springs** (*Designing Fluid Interfaces*): Critically-damped spring (`response: 0.28, dampingFraction: 0.88`) **only** for finger-tracked horizontal session swipe, sheet drag-to-dismiss, and Undo pill entry/exit, always inheriting gesture release velocity.
- **Pre-warmed CoreHaptics (`CHHapticEngine`)**:
  - Terminal key tap: sharp `0.35` intensity, `0.9` sharpness (`4ms` transient tick).
  - Modifier `Once → Lock`: distinct double-pulse (`0ms` + `45ms`) so thumb knows lock state without looking.
  - Decision confirm / Face ID Biogate approve: tactile `success` chord.
- **Global Navigation Architecture (Consistent Across All Screens)**:
  - Floating bottom Liquid Glass 4-tab pill: **Inbox** (Utkik + varv unified), **Term** (Kaj), **jj** (Repos), **System** (Heavy + Laptop + Docs + Biogate) + detached circular Liquid Glass action orb (context-adaptive: **Compose/Router** on Inbox, **Search** on Docs, **Quick Command** on jj).
  - *Note:* Docs is accessible via swipe-right from Inbox, Spotlight/Deep link from any `docs/*.html` ref inside threads/Term, and top-level in System — keeping the floating glass dock to a crisp, uncrowded 4 tabs.

---

## 3. All 8 Screens — Juice 1 Designs & Visual Critiques

### Screen 1: Decision Inbox (Utkik + varv Unified)
- **What it solves:** Replaces separate Inbox + Utkik + Router views with one attention-ranked Decision Inbox. Features a top **Decision Compression** batch card (*"3 threads ready to land → Approve all 3"*), claret-marked `Needs you` rows (`T842`, `U14`), quiet wheat-tinted `Working` rows (`T839`), live RTT indicator (`4ms`), and the floating iOS 26 Liquid Glass pill dock + detached Compose/Router orb.

- **Visual Critique & Engineering Fix:**
  - *Strong:* Editorial pacing, FT paper warmth, Liquid Glass pill dock + detached orb, zero visual clutter.
  - *Fix before shipping:* Remove Juice 1's CSS staggered `rankIn` entrance delay (`40–220ms`) — native iOS renders cached `mmap` rows at `t = 0ms` with zero fade-in latency. Add swipe-right to mark read/snooze and long-press preview peek.

---

### Screen 2: Thread & Decision Detail
- **What it solves:** Editorial FT article layout focusing 100% on the blocking decision (`Review & Choice` card with 3px black top rule, collapsible benchmark evidence, pre-highlighted `Recommended` option, inline own-answer input, and one filled teal primary CTA `"Confirm & Land T842"`), plus floating glass nav pills (`‹ Inbox`, `T842 Needs you`, `Transcript`) and the floating **4s Liquid Glass Undo Pill** (`Approved U14 spec · Undo 3s`).

- **Visual Critique & Engineering Fix:**
  - *Strong:* Hierarchy is unmistakable; the single teal primary button anchors the screen; the dark translucent Liquid Glass Undo pill with thin progress line has immediate contrast over FT paper.
  - *Fix before shipping:* Add `bottomContentInset` equal to the Undo pill height (+24pt) whenever the Undo pill is active so `"18:31 Worker W1220 started"` is never overlapped by the pill.

---

### Screen 3: Live Agent Session & Router
- **What it solves:** Kills chat-bubble clutter in favor of a swipeable editorial transcript (`VARV`, `SEGEL`, `ROUTER` tabs), bold 2px black rule marking user prompts, warm-paper syntax-highlighted tool disclosures (zero-JS coloring), image attachment preview chip, and a floating Liquid Glass single-row composer.

- **Visual Critique & Engineering Fix:**
  - *Strong:* Warm-paper Zig syntax colors read effortlessly; horizontal session tabs with claret rule feel crisp and newspaper-authentic.
  - *Fix before shipping:* Code blocks wrap cleanly or scroll with native rubber-banding without visible gray scrollbar chrome; tapping any `T#` or `docs/*.html` ref pushes the corresponding native view onto the nav stack instantly.

---

### Screen 4: Term — Live `agy` Metal Terminal + Context-Aware Command Dock
- **What it solves:** The crown jewel. 120Hz Metal-rendered Kaj cell grid on warm FT ivory paper (`#fffaf5`), numbered Kaj pane strip (`1 agy | 2 skal | 3 tern | 4 jjui | +`), **floating Liquid Glass App Command Dock** auto-populated for `agy` (`/plan`, `/grill-me`, `/goal`, `/compact`, `/boost`, `/swarm`, `/artifact`, `/learn`), 7-column FT ink-ruled ergonomic key grid with sticky `Ctrl`/`Alt`/`Shift` (`Once` vs `Lock`), and keyboard/command bar.

- **Visual Critique & Engineering Fix:**
  - *Strong:* Thumb ergonomics are dialled in — panes, app slash commands, modifiers, arrows, and command input sit in a tight, zero-waste bottom stack leaving maximum vertical room for live output.
  - *Fix before shipping:*
    1. In the prototype, the armed `Ctrl` key rendered teal text on black background (low contrast). Native implementation strictly uses **white text `#FFFFFF` on teal `#0D7680`** for `Mod Once` (with short bottom bar) and **white text on claret `#990F3D`** for `Mod Lock` (with full-width bottom bar).
    2. Note that `PhoneDeltaHeader` stays **22 bytes** (not 24) — byte 19 (`_pad`) is reused in-place for `app_kind: u8`!

---

### Screen 5: Term — Liquid Glass View Sheet & Skal Structured Table
- **What it solves:** Renders `skal`'s structured data tables (`~/.local/state/kaj/values/<pane>.edn` streamed over binary `AMP/1`) in crisp Tufte tabular style with live filter + sortable headers, paired with a floating iOS 26 Liquid Glass **Terminal View Sheet** for `Screen | Reader | Table`, `Wrap | Columns`, `Scrollback`, `Type size`, `Auto app commands (skal)` toggle, and `Copy visible screen`.

- **Visual Critique & Engineering Fix:**
  - *Strong:* Pure Edward Tufte table clarity (2px black rule, tabular mono numerals, zero vertical gridlines) underneath a warm floating Liquid Glass sheet with crisp optical separation.
  - *Fix before shipping:* Invert `STATE` semantic color so active `run` is teal/green and idle `sleep` is quiet muted `#66605C`; add a gentle bottom scrim gradient beneath the floating sheet so peeking table rows don't visually collide with the iPhone home indicator.

---

### Screen 6: jj — Native DAG Graph, Diff & Liquid Glass Confirm Sheet
- **What it solves:** Replaces fragile ASCII box-drawing characters with a razor-sharp native vector DAG rail (CoreGraphics/Metal paths at 3× Retina), clickable change rows with bookmark/thread badges, inline syntax-highlighted diff hunks on warm paper, and a floating iOS 26 Liquid Glass dry-run confirmation sheet showing the exact shell-escaped `jj` argv and warnings before execution.

- **Visual Critique & Engineering Fix:**
  - *Strong:* That continuous curved DAG rail with hollow `@` node, claret selected node, and teal `master` node is 10× cleaner than monospace box-drawing glyphs; the Liquid Glass rebase confirmation sheet feels genuinely native iOS 26.
  - *Fix before shipping:* Support left-swipe on any change row for quick `Squash` / `Abandon` / `Edit` (still gated by the Liquid Glass dry-run argv sheet so you never misfire on a phone).

---

### Screen 7: Docs — Tufte Explainer Reader
- **What it solves:** Reads laptop HTML explainers (`docs/liquid-glass.html`, `docs/ci-cd-design.html`, etc.) with FT Weekend / Edward Tufte typography, inline measured data visuals, minimal corner Liquid Glass orbs (`‹ Docs`, `Aa`), and a compact floating bottom `Contents ▾ | Search | Share` Liquid Glass pill that auto-retracts on scroll down.

- **Visual Critique & Engineering Fix:**
  - *Strong:* Effortless long-form reading comfort; floating glass orbs keep 95% of viewport dedicated to prose and charts.
  - *Fix before shipping:* **Caught a Tufte label collision in the bar chart!** The red dashed `2.0 ms budget` line crosses through `0.89 ms` and `1.01 ms`. In the native Swift/WKWebView stylesheet override, right-align numeric values in a dedicated column or draw the dashed budget line behind opaque `#fff1e5` label halos so numbers never collide with reference lines.

---

### Screen 8: System Command Center — Heavy Queues, Laptop & Face ID Biogate
- **What it solves:** Consolidates Heavy queues (laptop + `guix-builder` with inline Tufte sparkline & cache hit rate), Asahi M1 uptime + 2-step safe Reboot, and native **Face ID Biogate Approval** inside a floating iOS 26 Liquid Glass sheet — completely eliminating the slow Tailscale `:8446` Safari WebAuthn round-trip.

- **Visual Critique & Engineering Fix:**
  - *Strong:* The inline `guix-builder` sparkline + tabular telemetry strip is pure Tufte; the Liquid Glass Face ID Biogate sheet is crystal clear about exact command, host, request ID, and TTL countdown.
  - *Fix before shipping:* **Enforce dock consistency (`@gwevans6`):** the blurred dock behind the sheet showed `Threads / Router / System` — lock all screens to the single shared 4-tab `Inbox / Term / jj / System` component.

---

## 4. Context-Aware Terminal Command Dock (App-Specific Quick Actions)

### 4.1 Zero-Byte Wire Detection (`PhoneDeltaHeader` Byte 19)

In [`projects/virke/src/sgtg2.zig`](../../virke/src/sgtg2.zig), `PhoneDeltaHeader` is already 22 bytes with an unused padding byte at offset 19 (`_pad: u8 = 0`). We repurpose it **with zero extra bytes on the wire**:

```zig
pub const PHONE_FLAG_KEYFRAME: u8           = 1 << 0;
pub const PHONE_FLAG_CURSOR_VIS: u8         = 1 << 1;
pub const PHONE_FLAG_DEFLATE: u8            = 1 << 2; // upgraded to LZ4 block in AMP/1
pub const PHONE_FLAG_HAS_STRUCTURED_VAL: u8 = 1 << 3;
pub const PHONE_FLAG_ALT_SCREEN: u8         = 1 << 4; // NEW: TUI active (disable scrollback auto-load)
pub const PHONE_FLAG_PREDICT_ECHO_OK: u8    = 1 << 5; // NEW: ICANON && ECHO on PTY (safe for <8ms local echo)

pub const AppKind = enum(u8) {
    unknown = 0,
    skal    = 1,
    agy     = 2,
    claude  = 3,
    pi      = 4,
    tern    = 5,
    jjui    = 6,
    varv    = 7,
    nvim    = 8,
    shell   = 9,  // bash / zsh / fish
    build   = 10, // guix / bazel / make / zig build running in fg
};

pub const PhoneDeltaHeader = extern struct {
    pane_id: u16 = 0,
    gen: u64 align(1) = 0,
    cols: u16 = 0,
    rows: u16 = 0,
    cursor_x: i16 = 0,
    cursor_y: i16 = 0,
    flags: u8 = 0,
    app_kind: u8 = 0,     // replaces `_pad` at byte 19 — ZERO wire overhead!
    changed_rows: u16 = 0,
};
```

**How `kaj` classifies `app_kind` in < 5 µs (`projects/kaj/src/vt_pane.zig`):**
1. **Priority 1 — Signed OSC 7577 resume record** (already tracked for `agy`, `pi`, `tern`, `jjui`, `varv`, `skal`).
2. **Priority 2 — PTY foreground process group** (`tcgetpgrp(pty_master_fd)` → `/proc/<pgrp>/comm` + `argv[0]` basename — already read in `vt_pane.zig:1682`!). Distinguishes when `skal` spawns `claude`, `agy`, `make`, `guix`, `bazel`, or `nvim` in the foreground, switching the iPhone's Command Dock **on the very next frame** (~2–4ms)!
3. **Priority 3 — `termios` `c_lflag` inspection** (`ICANON | ECHO` set and `!alt_screen`) drives `PHONE_FLAG_PREDICT_ECHO_OK` so the iPhone knows automatically when local predictive echo is safe (ON in shell/agy/claude prompts, OFF in `sudo`/passphrase/`tern`/`jjui` normal mode).

### 4.2 Per-App Command Palettes (Tap = Instant Send vs. Prefill)

Commands split into two crisp interaction classes:
- **Immediate (`send`)**: Tapping sends the command + `\r` (or raw hotkey sequence) immediately with a `4ms` rigid haptic tick.
- **Prefill (`fill`)**: Tapping inserts `/command ` into the command bar (or directly into the PTY without `\r`) and raises focus so you dictate/type the argument. *(Marked subtly with a trailing space / ellipsis.)*

| `app_kind` | Primary Row (Always Visible in Liquid Glass Strip) | Secondary / Long-Press & MRU Learned |
|---|---|---|
| **`agy`** (`2`) | `/plan` (fill) · `/grill-me` (fill) · `/goal` (fill) · `/compact` (send) · `/boost` (fill) · `/swarm` (fill) · `/artifact` (send) · `/learn` (fill) | `/schedule`, `/browser`, `/teamwork`, `Esc` (interrupt), `Ctrl+C`, `yes`, `proceed` |
| **`claude`** (`3`) | `/compact` (send) · `/clear` (send) · `/diff` (send) · `/rewind` (send) · `/plan` (fill) · `/model` (send) · `/cost` (send) · `/review` (send) | `/resume`, `/context`, `/mcp`, `/doctor`, `Shift+Tab` (mode toggle) |
| **`pi`** (`4`) | `/ultrareview` (send) · `/compact` (send) · `/skill:obs` (fill) · `/skill:kaj` (fill) · `/skill:jj-tidy` (send) · `/skill:retro` (send) | `/skill:explain`, `/skill:agentic-pbt`, `/skill:test-eval`, `/skill:librarian` |
| **`skal` / `shell`** (`1`, `9`) | `make check` (send) · `make status` (send) · `make doctor` (send) · `make reload` (send) · `jj st` (send) · `obs` (fill) · `brain search ` (fill) | `make ci`, `make ci-status`, `make home`, `utkik`, `ps \| top 5 :mem` |
| **`tern`** (`5`) | `SPC SPC` (find file) · `SPC /` (search) · `SPC ,` (buffers) · `SPC g g` (jj) · `SPC e` (tree) · `:w` (save) · `:q` (quit) · `Esc` | `u` (undo), `Ctrl+r` (redo), `s` (jump), `SPC h k` |
| **`jjui`** (`6`) | `d` (diff) · `s` (squash) · `r` (rebase) · `b` (bookmark) · `n` (new) · `e` (edit) · `u` (undo) · `p` (push) | `c` (commit), `D` (describe), `a` (abandon), `/` (revset) |
| **`varv`** (`7`) | `status` · `threads` · `queue` · `usage` · `pause` · `resume` | `:help`, `Ctrl+D` |
| **`nvim`** (`8`) | `Esc` · `:w` · `:q` · `:wq` · `/` (fill) · `gg` · `G` · `u` | `Ctrl+r`, `zz`, `:noh` |
| **`build`** (`10`) | `Ctrl+C` (abort) · `Scroll ↑` · `Copy err` · `New tab` | Auto-shown when `make`/`bazel`/`guix` occupies foreground |

**Personal Frequency Adaptation (On-Device, Zero Cloud):**
Every time you type a command or slash command into an `app_kind`, a tiny local SQLite table (`app_cmd_freq(app_kind, cmd, uses, last_used)`) records it with exponential decay ($\tau = 14\text{ days}$). The rightmost slots of the Liquid Glass Command Dock dynamically promote your real most-used commands while keeping your pinned top 4 rock-steady (muscle memory never shifts unexpectedly!).

---

## 5. Roofline Performance & Custom Protocol (`AMP/1`)

### 5.1 Working Backward from the Hardware Roofline

| Metric | Current Phone PWA (`varv.web` Scittle + SSE + WS) | Native `Agents.app` + `agents-gw` (`AMP/1`) | Speedup & Why |
|---|---|---|---|
| **Cold Launch → Interactive Pixels** | `850 – 1,600 ms` (1 MB `scittle.js` + SCI eval + Replicant) | **`22 – 35 ms`** | AOT Swift + `mmap` 64 KB binary snapshot before `didFinishLaunching` returns; zero JS/frameworks |
| **Term Key → Local Photon** | `65 – 140 ms` | **`< 8.33 ms` (1 frame @ 120Hz)** | Mosh-style client-side predictive echo directly into Metal instance buffer |
| **Term Key → Remote Confirmed** | `65 – 140 ms` (50ms Kaj poll + base64 JSON + WS + DOM) | **`4 – 11 ms` (Wi-Fi)** / **`24 – 40 ms` (5G)** | Push-based `kaj.sock` `KajOp.phone_sub` → raw `sgtg2` bytes inside QUIC Unreliable Datagram → 1 Metal draw call |
| **GPU Cost per Terminal Frame** | `6 – 14 ms` (Safari DOM layout + JS HSL color loop) | **`< 0.15 ms`** | Single instanced draw call (4,800 cells = 76 KB ring), SDF glyph atlas, 12-op Metal warm-paper fragment shader |
| **Wi-Fi ↔ 5G Network Handoff** | `4,000 – 15,000 ms` (Safari zombie SSE teardown + reconnect) | **`0 ms` dropped session** | **QUIC Connection Migration** (`CID` persists across IP/interface changes over Tailscale UDP!) |
| **Tab / Pane Switch** | `40 – 180 ms` (lazy SCI eval + full Replicant diff) | **`< 4 ms` (instant)** | Pre-allocated view controllers + persistent pane grid ring buffer + 0ms transition |
| **Bandwidth (Diffs & Transcripts)** | Uncompressed JSON / per-response gzip | **~75% smaller** | Binary CBOR/packed structs + **pre-trained Zstd dictionary** tuned on Clojure/Zig/Markdown/jj diffs |

### 5.2 Laptop Edge Daemon: `agents-gw` (Static Zig 0.17 Binary, < 5 MB RSS)

Instead of routing the iPhone through Babashka/JVM `varv.web` (which currently opens a new Unix socket to `kaj.sock` every 50ms, base64-encodes binary frames into JSON, opens a new loopback TCP socket to `utkik` per request, and polls `jj` every 15s), we introduce **`agents-gw`** — a single-threaded, `io_uring`-driven static Zig daemon (~350 KB binary, < 5 MB RSS) running alongside `kaj`, `utkik`, and `varv`:

```mermaid
flowchart LR
  subgraph Phone["iPhone (Agents.app — Zero-Framework Swift + Metal)"]
    UI["UIKit + Liquid Glass Chrome"]
    Metal["KajMetalView (120Hz, 1 Draw Call, GPU Paper Shader)"]
    Echo["PredictEcho + AmpCodec"]
    QUIC["Network.framework NWProtocolQUIC (0-RTT + Migration)"]
    SE["Secure Enclave + Face ID"]
    UI --> Echo
    Echo --> Metal
    Echo <--> QUIC
    SE <--> QUIC
  end

  subgraph Laptop["Asahi M1 Laptop (agents-gw — Static Zig <5 MB RSS)"]
    GW["agents-gw (io_uring + QUIC v1 + RFC 9221 Datagrams)"]
    Kaj["kaj.sock (Push KajOp.phone_sub / sgtg2)"]
    Utkik["utkik daemon (Events + Malm Core)"]
    Varv["varv super + messages.jsonl (inotify)"]
    JJ["jj repos (.jj/op_store inotify)"]
    Bio["/run/biogate/req.sock"]
    GW <-->|"Unreliable Datagrams (raw sgtg2)"| Kaj
    GW <-->|"Stream 0 (Binary Sync)"| Utkik
    GW <-->|"Stream 0 & 1 (Zstd Dict)"| Varv
    GW <-->|"Stream 1 (Zstd Diffs)"| JJ
    GW <-->|"Stream 3 (Push Challenge)"| Bio
  end

  QUIC <==>|"Tailscale UDP :8449"| GW
```

**Why this destroys every current bottleneck in `varv.web`:**
1. **Zero 50ms Kaj polling:** `agents-gw` registers once with `kaj.sock` via `KajOp.phone_sub` (`0x0301`). The instant a PTY byte commits to the SGTG v2 slab, `kaj` pushes the 22-byte header + RLE rows over `kaj.sock`, and `agents-gw` blasts those exact bytes into a QUIC Datagram (preserving `phone_sync.malm`'s Z3-verified `<= 2` in-flight backpressure window!).
2. **Zero 150ms transcript polling & zero 15s `jj` polling:** Linux `inotify` watches `messages.jsonl` (appends push delta lines immediately!) and `.jj/repo/op_store/heads/` (log updates only when an actual `jj` op happens!).
3. **Zero Base64 or JSON on hot paths:** `sgtg2` frames flow byte-for-byte untouched from `kaj` to Metal; inbox patches and structured `skal` tables flow as compact little-endian packed structs / CBOR.
4. **0-RTT Reconnect + Seamless Mobility:** Walking from your desk (Wi-Fi) out the door (5G) migrates the QUIC connection seamlessly without losing a single terminal keystroke or SSE event. When the iPhone wakes from lock screen, QUIC 0-RTT sends `Sub(last_rev, last_pane_gen)` in the very first UDP packet — full sync completes in **1 RTT**.
5. **Fallback Compatibility:** `varv.web` remains untouched on its existing port for desktop browsers; `agents-gw` runs independently on UDP `:8449` over Tailscale.

### 5.3 `AMP/1` Binary Wire Format (Minimal, Self-Contained)

**A. Unreliable QUIC Datagrams (Term Hot Path):**
```
Client → Server (Key / Input):
  [u8 tag=0x01][u16 pane_id][u32 input_seq][u8 flags (bit0=bracketed_paste)][u16 len][utf8/vt bytes...]
Client → Server (Frame ACK):
  [u8 tag=0x02][u16 pane_id][u64 ack_gen]
Server → Client (Cell Grid Delta — raw sgtg2!):
  [u8 tag=0x10][u32 last_input_seq_applied][raw PhoneDeltaHeader (22B) + RLE RowDeltas (or LZ4 block if >900B)]
```
*Notice `last_input_seq_applied`!* That 4-byte field enables **exact Mosh-style predictive echo reconciliation** — the iPhone knows precisely which locally echoed keystrokes are now confirmed by the laptop PTY and removes their subtle prediction underline with zero flicker!

**B. Reliable Multiplexed QUIC Streams (8-Byte Fixed Frame Header):**
```
struct AmpFrameHeader {
    u8  msg_type;  // 0x20 InboxPatch, 0x21 ThreadFull, 0x22 DecideCmd, 0x23 DecideAck,
                   // 0x30 TranscriptChunk, 0x40 JjLog, 0x41 JjDiffChunk, 0x42 JjPlan,
                   // 0x50 SkalTable, 0x60 HeavySnap, 0x70 BiogateChallenge, 0x71 BiogateSig
    u8  flags;     // bit0=zstd_dict, bit1=final_chunk, bit2=idempotent_retry
    u16 req_id;    // correlates RPC responses; 0 for server-initiated push
    u32 payload_len;
};
```
Every mutating command (`DecideCmd`, `JjRun`, `Say`, `Reboot`) carries a client-generated `u128` idempotency UUID — safely retried across packet loss or app suspension with exact-once execution guaranteed by `utkik.db`'s `commands` table and `varv`'s outbox!

---

## 6. Zero-Framework Native iOS Engineering Blueprint

### 6.1 Module Layout (Zero SPM Third-Party Dependencies!)

Only Apple system frameworks (`UIKit`, `Metal`, `CoreText`, `Network`, `Security`, `LocalAuthentication`, `CoreHaptics`, `Compression` [system LZ4/Zstd!], `libsqlite3.tbd`):

```
AgentsApp/
├── AgentsCore/          # Pure Swift value types, state reducers, Malm-ported phone_sync & predictive echo
│   ├── AmpCodec.swift         # Zero-copy UnsafeRawBufferPointer encoder/decoder for AMP/1 + sgtg2
│   ├── PredictEcho.swift      # Deterministic client-side terminal echo state machine (tested via PBT/DST!)
│   ├── AppCommands.swift      # Per-app command registry (agy/claude/pi/skal/tern/jjui) + SQLite MRU decay
│   ├── MmapSnapshot.swift     # 64KB cold-boot binary snapshot (inbox + last pane) -> <30ms first paint
│   └── LocalStore.swift       # Thin C sqlite3 WAL wrapper (scrollback cache, command MRU, offline queue)
├── AgentsNet/           # Network.framework QUIC transport + Secure Enclave auth + Biogate
│   ├── QuicClient.swift       # NWConnectionGroup / NWProtocolQUIC (0-RTT, datagrams, connection migration)
│   └── BiogateSigner.swift    # LocalAuthentication Face ID + Secure Enclave Ed25519/P-256 signing
├── AgentsMetal/         # 120Hz ProMotion Terminal & Liquid Glass GPU Engine
│   ├── KajMetalView.swift     # CAMetalLayer, triple-buffered 76KB cell ring, 1 instanced draw call
│   ├── GlyphAtlas.swift       # CoreText -> 2048x2048 r8Unorm JetBrains Mono atlas (mmap cached)
│   ├── TermShaders.metal      # Instanced cell quad + 12-op GPU warm-paper WCAG color remapping shader
│   └── GlassChrome.swift      # iOS 26 UIGlassEffect wrapper + custom Metal bezel refraction fallback
└── AgentsUI/            # Pure UIKit screens (zero SwiftUI List/ScrollView stutter)
    ├── LiquidDockController.swift  # Shared 4-tab floating Liquid Glass pill + detached context orb
    ├── InboxViewController.swift   # Decision Compression header + UICollectionView diffable rows
    ├── ThreadViewController.swift  # FT editorial detail + Decision Cards + 4s Coyote-Time Undo Pill
    ├── SessionViewController.swift # Horizontal swipeable agent transcripts + zero-alloc syntax highlighter
    ├── TermViewController.swift    # KajMetalView + App Command Dock + 7-col key grid + View Glass Sheet
    ├── JjViewController.swift      # CoreGraphics/Metal DAG rail + streaming diff + Glass Confirm Sheet
    ├── DocsViewController.swift    # Fast HTML explainer reader with Tufte CSS injection & glass pills
    └── SystemViewController.swift  # Heavy queues + Tufte sparkline + Laptop + Biogate Face ID Sheet
```

### 6.2 `TermShaders.metal` — How 120Hz Warm-Paper Rendering Costs < 0.15 ms

Instead of rebuilding DOM nodes and running HSL binary-search loops in JavaScript on the CPU:
1. **`AmpCodec.swift`** decodes incoming `sgtg2` RLE runs directly into a flat contiguous `UnsafeMutablePointer<GpuCell>` array (16 bytes per cell) inside the next slot of a triple-buffered `MTLBuffer` (`MTLResourceStorageModeShared` — zero PCIe copy on Apple Silicon unified memory!):

```metal
struct GpuCell {
    uint16_t glyph_idx; // index into 2048x2048 r8Unorm JetBrains Mono atlas
    uint16_t attrs;     // bit0 bold, bit1 italic, bit2 underline, bit3 cursor, bit4 predict_echo
    uint32_t fg_rgba;   // raw Kaj sgtg2 color
    uint32_t bg_rgba;   // raw Kaj sgtg2 color
    uint16_t col;
    uint16_t row;
}; // exact 16 bytes -> 4,800 cells (120x40) = 76.8 KB per frame

// 12-op GPU warm-paper ink remap (replaces JS HSL binary search!)
inline half3 remapPaperInk(half3 rgb) {
    half y = dot(rgb, half3(0.2126h, 0.7152h, 0.0722h));
    half c = max(rgb.r, max(rgb.g, rgb.b)) - min(rgb.r, min(rgb.g, rgb.b));
    // Default dark-theme near-white -> FT editorial ink (#33302e)
    if (c < 0.18h && y > 0.48h) return half3(0.200h, 0.188h, 0.180h);
    // Chromatic accent -> scale linear brightness to WCAG <= 0.14 on #fffaf5
    half scale = min(1.0h, 0.14h / max(y, 0.001h));
    return saturate(mix(half3(y * scale), rgb * scale, 1.25h));
}
```

2. **One single `drawPrimitives(.triangleStrip, vertexStart: 0, vertexCount: 4, instanceCount: cellCount)`** draws the entire terminal screen.
3. Cursor cell renders crisp `#990F3D` claret block with `#FFFAF5` inverted glyph; predicted-echo cells (`attrs & 16`) render with a subtle `1px` muted underline until `last_input_seq_applied` catches up.

### 6.3 Verification Plan (Matching Your Testing Policy)

No brittle example/mock unit tests — verify the critical cores properly:
- **Malm + Z3:** Extend [`projects/kaj/src/phone_sync.malm`](../../kaj/src/phone_sync.malm) to prove `app_kind` propagation & `last_input_seq_applied` monotonicity; keep the `<= 2` in-flight window formally verified.
- **Deterministic Simulation Testing (DST) & PBT+Reach:** Fuzz `AmpCodec` + `PredictEcho` + QUIC packet reorder/drop/duplication/migration against an oracle terminal grid to prove: (1) local predictions always converge to exact authoritative PTY state within 1 confirmed frame, (2) zero crashes/OOB reads on arbitrary malformed `sgtg2` frames, (3) every command retry is idempotent.
- **On-Device Roofline Benchmark Harness:** Built-in debug HUD (`Term → View → Perf`) displaying live p50/p99 Metal GPU frame time (`ms`), QUIC RTT (`ms`), and key-to-photon latency (`ms`).

---

## 7. Phased Build Roadmap

1. **Phase 1 — Wire & Gateway (`kaj` + `agents-gw`)**: Repurpose `PhoneDeltaHeader._pad` → `app_kind: u8` + `flags` bits 4–5 in `virke/sgtg2.zig` and `kaj/src/phone.zig`; build minimal Zig `agents-gw` speaking `AMP/1` over QUIC to `kaj.sock` + `utkik`.
2. **Phase 2 — Metal Terminal Core (`AgentsCore` + `AgentsMetal` + Screen 4/5)**: Ship the iPhone Term screen first with `KajMetalView`, predictive echo, warm-paper Metal shader, and the **App-Aware Liquid Glass Command Dock** (`agy`/`claude`/`pi`/`skal`/`tern`/`jjui`).
3. **Phase 3 — Decision Inbox & Sessions (Screens 1–3)**: `mmap` instant-boot Decision Inbox with Decision Compression batching, Thread Detail + 4s Undo Pill, and swipeable Agent Sessions.
4. **Phase 4 — `jj`, Docs & Native Face ID Biogate (Screens 6–8)**: Native vector DAG rail + Zstd streaming diffs, Tufte Docs reader, Heavy queues + sparkline, and Secure Enclave Face ID Biogate replacing Tailscale `:8446` WebAuthn.
