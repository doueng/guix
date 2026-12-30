# Router triage distillation

Distills a small Qwen3 model on Colab to predict the `varv` Router's first routing decision (`new`, existing thread ID, or `none`) from historical Router transcripts, with local `llama-cpp` evaluation.

```sh
snabb eval/colab/router/run.bb --out /tmp/router-run
snabb eval/colab/router/local.bb /tmp/router-run/Qwen3-1.7B-router-q8_0.gguf \
  /tmp/router-run/router-dataset.jsonl --out /tmp/router-run/local.json
```

- `dataset.bb`: builds 80/20 time-split JSONL from `conversations/router` (+ `continued-in`) and `super.db` (defaults `--state` to `~/.local/share/bbh`; candidates: named `T\d+`, 22 most recent, up to 8 lexical matches, capped at 32; scrubs emails, secrets, and long hex).
- `router-distill.ipynb`: zero-shot eval, 3-epoch LoRA fine-tune (L4/A100 bf16 or T4 fp32/fp16 skipping 4B), post-tune eval, and Q8_0 GGUF export.
- `run.bb`: provisions a Colab GPU (L4 -> T4), runs the notebook detached, polls `progress.txt`, downloads artifacts + `spend.edn`, and stops the VM.
- `local.bb`: evaluates the exported GGUF locally via `guix shell llama-cpp` with option-constrained grammar.
