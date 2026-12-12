# eko

Push-to-talk dictation for the Apple M1 under Asahi Linux, in Zig: Hex's
(https://github.com/anomalyco/hex) Parakeet dictation without the resident
app. Hold a key, speak, let go: the text is typed into the focused window.

- **Nothing stays resident.** `eko dictation start` forks a session for one
  dictation, which exits once the text is typed. Idle eko costs no memory,
  no wakeups and no open microphone.
- **The model is Hex's file.** Parakeet Unified EN 0.6B, Q8_0 GGUF, mapped
  read-only from `~/.local/share/hex/models` (`$EKO_MODEL`). It is faulted in
  while you speak; between dictations it is only page cache.
- **NEON on the P-cores.** The mel front end, the FastConformer encoder (SDOT
  Q8_0, FMLAL f16) and RNN-T greedy decoding are all Zig, with no
  allocation after init (TIGER_STYLE).
- **HUD only while it is used.** A small pill at the bottom centre, drawn by
  the CPU into shared memory on a layer-shell surface: live microphone bars
  while it listens, dots while it transcribes. The colours come from
  `~/.config/design/tokens.edn`. There is no GPU device and no swapchain.

## Use

    eko dictation start          # on key press: record
    eko dictation stop           # on release: transcribe and type (wtype)
    eko dictation stop --print   # print instead; exit 4 if nothing was said
    eko dictation toggle
    eko transcribe FILE.wav...   # 16 kHz mono s16; timings on stderr

Logs: `~/.local/state/eko/eko.log`, one line of timings per dictation.

## Build and check

    guix shell -e '(load "zig.scm")' -- zig build --release=fast --prefix build
    ./check.sh          # unit tests, golden transcripts, dictation e2e, HUD over headless segel
    ./check.sh --perf   # by hand, on a quiet machine: bench/budgets
    bench/vs-hex.sh OUT.tsv   # by hand: Hex and eko on the same audio (virtual mic)
    guix build -f guix.scm
