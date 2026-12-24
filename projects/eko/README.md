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
- **Fewer layers if you like.** A model pruned to 1 to 24 encoder layers
  runs as it is, on the CPU and the Neural Engine, in proportionally less
  time; the depth is `parakeet.encoder.layers` in the file, else
  `stt.parakeet.encoder.n_layers`, else the blocks it holds.
- **NEON on the P-cores.** The mel front end, the FastConformer encoder (SDOT
  Q8_0, FMLAL f16) and RNN-T greedy decoding are all Zig, with no
  allocation after init (TIGER_STYLE).
- **The Neural Engine when ane-d runs.** With ane-d
  (/home/engstrand/projects/ane-d; ~/guix runs it as the Home service
  `ane-d`) serving, the encoder's linears (about 80
  percent of its work) run on the M1's ANE via protocol `ANE2` (P0 realtime
  priority, double-buffered 15-matrix block slab streaming with per-block
  prefetch hints, and automatic `ANE1` fallback for older daemons): eko writes
  and reads the engine's buffers directly (src/ane.zig), keeping pinned ANE RAM
  under ~100 MiB and cold reloads around ~12 ms once cached. Without it, or on
  any failure, the encoder runs on NEON as before. `ANE_DISABLE=1` or
  `EKO_ANE=0` forces the CPU.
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

To keep dictations as training data, set `EKO_CAPTURE_DIR=DIR` where eko starts,
or pass `--capture-dir DIR` to `start`, `stop` or `toggle` (the stop's wins).
Each dictation with words in it then leaves `DIR/wav/<UTC time>-<pid>.wav` and
a line in `DIR/manifest.jsonl` (`audio_filepath` relative to DIR, `duration`,
`text`, `timestamp`, `model`), readable only by you. By default nothing is kept.

Logs: `~/.local/state/eko/eko.log`, one line of timings per dictation.

## A model of your own voice

`tools/voice` makes clips of you on the laptop, tunes Parakeet on them on a Colab
GPU, and compares the result with today's model. In that directory:

    ./voice.bb prompts ~/eko-voice                 # sentences from your own thread titles and commits
    ./voice.bb record ~/eko-voice                  # read them aloud; 300 clips is about 30 minutes
    ./voice.bb import ~/eko-voice CAPTURE_DIR      # or correct what EKO_CAPTURE_DIR kept
    ./voice.bb score ~/eko-voice                   # today's word error rate on every 8th clip, held out
    ./voice.bb pack ~/eko-voice                    # voice.tar.gz, for My Drive/eko-voice

Put eko's own GGUF in My Drive/eko-voice too, then run the notebook (from a copy
elsewhere, as the CLI writes its output beside it):

    colab new -s eko --gpu L4 && colab drivemount -s eko
    colab exec -s eko --timeout 0 --env MODE=distill --env TARGET_LAYERS=12 -f eko-distill-pruned.ipynb
    colab stop -s eko

`MODE=finetune` keeps all 24 layers; `distill` keeps TARGET_LAYERS of them (12 or
16) and trains them against the full model. It writes `eko-voice-*-Q8_0.gguf` to
Drive only if your clips transcribe better (finetune) or no worse (distill) and
LibriSpeech loses at most 0.5 points. Compare on the laptop, then switch with
`EKO_MODEL`:

    ./voice.bb score ~/eko-voice ~/.local/share/eko/{parakeet-unified-en-0.6b,eko-voice-distill-12L}-Q8_0.gguf

`gguf_patch.py` and `gguf_prune_pack.py` put the trained weights into eko's file
format; they need `guix shell -e '(load "python-gguf.scm")' python python-numpy`.

## Build and check

    guix shell -e '(load "zig.scm")' -- zig build --release=fast --prefix build
    ./check.sh          # unit tests, golden transcripts, dictation e2e, HUD over headless segel, tools/voice
    ./check.sh --perf   # by hand, on a quiet machine: bench/budgets
    guix build -f guix.scm
