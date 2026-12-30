# moonshine-mini

CPU Moonshine speech recognition (`tiny` 34M v2, `small` 123M v2, `base` 58M v1) on Guix ONNX Runtime (`manifest.scm`, cached in `.env/`), with an `eko`-compatible dictation CLI.

## CLI (`bin/moonshine-mini`)

```sh
moonshine-mini download [tiny|base|small] [--quant int8|fp32]
moonshine-mini transcribe [--model NAME | --model-dir DIR] FILE.wav...
moonshine-mini dictation start|stop [--print]|toggle
moonshine-mini bench DIR [--models tiny,base] [--with-eko] [--all]
```

- **Models:** `~/.local/share/moonshine-mini/NAME` (`$MOONSHINE_MINI_MODEL`, default `tiny`). `download` verifies pinned sizes and SHA-256 hashes before swapping.
- **Dictation:** Matches `eko` (`stop --print` prints to stdout, exit `0` text / `4` silent / `1` error; no HUD). Logs timings to `~/.local/state/moonshine-mini/moonshine-mini.log`.
- **Voice fine-tuning:** Edit `colab/build_notebook.py` (run it to regenerate `colab/moonshine-voice-finetune.ipynb`; consumes `voice.tar.gz` from `projects/eko/tools/voice/voice.bb`).

## Test

```sh
bazel test --config=fast //projects/moonshine-mini/...          # syntax, notebook, CLI boundary
bazel test //projects/moonshine-mini:ruff_and_properties_test   # manual: ruff + ONNX properties (PROPS_SEED / PROPS_SCALE)
bazel test //projects/moonshine-mini:published_model_test       # manual: installed model check
```
