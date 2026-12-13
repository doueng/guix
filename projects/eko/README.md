# eko

Push-to-talk dictation for the Apple M1 under Asahi Linux, in Zig: Parakeet
dictation, as in Hex (https://github.com/anomalyco/hex), without a resident
app. Hold a key, speak, let go: the text is typed into the focused window.

- **Nothing stays resident.** `eko dictation start` forks a session for one
  dictation, which exits once the text is typed. Idle eko costs no memory,
  no wakeups and no open microphone.
- **One model file.** Parakeet Unified EN 0.6B, Q8_0 GGUF (the file Hex
  downloads, sha256 4b50b6dd862bf6e346929aaf4f5eaacec003bfa3f56462d6c874b41ef2f38795),
  mapped read-only from
  `~/.local/share/eko/parakeet-unified-en-0.6b-Q8_0.gguf` (`$EKO_MODEL`). It is faulted in
  while you speak; between dictations it is only page cache.
- **NEON on the P-cores.** The mel front end, the FastConformer encoder (SDOT
  Q8_0, FMLAL f16) and RNN-T greedy decoding are all Zig, with no
  allocation after init (TIGER_STYLE).
- **The Neural Engine when ane-d runs.** With ane-d
  (/home/engstrand/projects/ane-d; ~/guix runs it as the Home service
  `ane-d`) serving, the encoder's linears (about 80
  percent of its work) run on the M1's ANE: eko names where each matrix lives
  in the GGUF, ane-d keeps them resident until idle, and eko writes and reads
  the engine's buffers directly (src/ane.zig). Without it, or on any failure,
  the encoder runs on NEON as before. A dictation asks ane-d to load at the
  press, so only one released before the load is done (about 0.3 s, 60 s
  after the last use) runs on NEON. `EKO_ANE=0` forces the CPU.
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
    guix build -f guix.scm
