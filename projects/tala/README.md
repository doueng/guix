# tala

Tala (Swedish: speak) is a local text-to-speech CLI powered by Kokoro-82M on
Guix's ONNX Runtime + `espeak-ng`, streaming 24 kHz audio straight to PipeWire
(`pw-cat`).

## Use

    tala "Hello from your laptop."
    echo "Build passed." | tala
    tala --voice af_bella --speed 1.05 --stats "Circle the budget window."
    tala --out reply.wav "Saved to disk instead of playing."
    tala --voices
    tala download                    # fetches fp32 model (311 MB, fastest on M1 NEON) + voices (27 MB)
    tala download --model int8       # or fp16

Models are cached under `$XDG_DATA_HOME/tala` (`~/.local/share/tala`). The first
run downloads `kokoro-v1.0.onnx` and `voices-v1.0.bin` automatically unless
`--no-download` is passed.

Environment variables: `TALA_VOICE` (default `af_heart`), `TALA_SPEED` (`1.0`),
`TALA_LANG` (`en-us`), `TALA_MODEL` (`fp32`), `TALA_THREADS` (`8`),
`TALA_DATA_DIR`, `TALA_PLAYER`.

## Check

    bazel test --config=fast //projects/tala/...
    bazel test //projects/tala:ruff_and_properties_test
