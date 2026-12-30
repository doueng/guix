# eko

Stateless push-to-talk Parakeet Unified EN 0.6B (`Q8_0` GGUF) dictation in Zig for Apple M1 (NEON + optional `ane-d` ANE2 offload + shm layer-shell HUD).

- **Zero idle footprint:** Each dictation forks a session and exits once text is typed; the model (`~/.local/share/eko/parakeet-unified-en-0.6b-Q8_0.gguf`, override `$EKO_MODEL`) is `mmap`'d read-only. Pruned 1–24 layer encoders work out of the box.
- **ANE offload:** Uses `projects/ane-d` (Home service `ane-d`) over `ANE2` (P0 realtime, slab streaming, `EKO_ANE_ROWS=64|128|256`, default 64) with automatic NEON fallback. Disable with `EKO_ANE=0` or `ANE_DISABLE=1`.
- **HUD:** CPU-rendered shm layer-shell pill styled from `~/.config/design/tokens.edn`. Logs timings to `~/.local/state/eko/eko.log`.

## CLI

```sh
eko dictation start|stop|toggle [--print] [--capture-dir DIR]
eko transcribe [--stream] FILE.wav...   # 16 kHz mono s16 WAV
eko inspect MODEL.gguf
```

`--print` prints text to stdout (exit 4 if silent) instead of typing via `wtype`. Set `EKO_CAPTURE_DIR` or `--capture-dir` to save recordings (`wav/` + `manifest.jsonl`) for voice tuning.

## Voice tuning (`tools/voice/`)

Record/score/pack clips with `tools/voice/voice.bb` (`prompts`, `record`, `import`, `score`, `pack`), train/distill with `tools/voice/eko-distill-pruned.ipynb`, and pack GGUF weights with `gguf_patch.py` / `gguf_prune_pack.py` (using `tools/voice/python-gguf.scm`).

## Build & test

```sh
bazel build //projects/eko:eko_release_fast
bazel test --config=fast //projects/eko/...   # unit + virke_guard_test
bazel test //projects/eko:eko_e2e_test        # golden, ANE/CPU, dictation/HUD/voice e2e
bazel test //projects/eko:eko_perf_test       # bench/budgets
guix build -f guix.scm
```
