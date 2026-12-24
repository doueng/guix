"""Writes moonshine-voice-finetune.ipynb.

The notebook carries copies of the runtime's own modules, so the WER it reports
is that of the code and files the laptop will run. Edit here, never the .ipynb:
check.sh fails when the two differ.

    python3 colab/build_notebook.py [--check]
"""

import json
import sys
from pathlib import Path

HERE = Path(__file__).parent
PACKAGE = HERE.parent / "src" / "moonshine_mini"
NOTEBOOK = HERE / "moonshine-voice-finetune.ipynb"
MOONSHINE_COMMIT = "d8d8fa29d05ca67441a7719e70099f9f48917a93"

INTRO = """# Moonshine tuned to your voice

Fine-tunes Moonshine Tiny (34M) or Small (123M) on the recordings you made for eko, with
Moonshine's own LoRA trainer, and exports int8 files that `moonshine-mini` loads as they are.
Base is an older architecture that this trainer does not support.

**Input:** `My Drive/eko-voice/voice.tar.gz`, from `bb voice.bb pack DIR` (`manifest.jsonl` and `wav/`).
Clips marked `test` are never trained on.

**Output:** `My Drive/eko-voice/moonshine-<size>-voice.tar.gz` and a `...-result.json` with the scores.

**Privacy:** your recordings go to your Google Drive and to this Colab machine.

**From the laptop** (a T4 is enough; an L4 is faster):

```
colab new -s moonshine --gpu T4
colab drivemount -s moonshine
colab exec -s moonshine --timeout 0 -f moonshine-voice-finetune.ipynb
colab stop -s moonshine
```

**In a browser:** choose a GPU under *Runtime > Change runtime type*, then *Runtime > Run all*,
and at the end *Runtime > Disconnect and delete runtime*.
"""

INSTALL = f"""# 1. Install, all pinned: the trainer and exporter, the quantizer and Moonshine's scripts.
!nvidia-smi --query-gpu=name,memory.total --format=csv,noheader
!pip install -q "moonshine-voice[finetune]==0.1.6" "onnx_shrink_ray==0.0.11" onnxruntime
!test -d /content/moonshine || git clone -q --filter=blob:none --no-checkout https://github.com/moonshine-ai/moonshine /content/moonshine
!git -C /content/moonshine sparse-checkout set scripts && git -C /content/moonshine checkout -q {MOONSHINE_COMMIT}
!mkdir -p /content/lib/moonshine_mini && touch /content/lib/moonshine_mini/__init__.py"""

DATA = """# 2. Your recordings. After `colab drivemount` the mount below is already there.
import json
import os
import random
import shutil
import subprocess
import sys
from pathlib import Path

import torch

assert torch.cuda.is_available(), 'No GPU: choose a T4 or L4 runtime.'
SIZE = os.environ.get('MOONSHINE_SIZE', 'tiny')  # or 'small'
assert SIZE in ('tiny', 'small')
SITES = 'both'     # encoder and decoder: a voice is acoustics as well as words
MAX_STEPS = 1500   # training stops earlier once held-out loss stops falling
CANARY = 200       # LibriSpeech clips that check general English

DRIVE = Path(os.environ.get('EKO_VOICE_DIR', '/content/drive/MyDrive/eko-voice'))
if not DRIVE.exists():
    from google.colab import drive

    drive.mount('/content/drive')
WORK = Path('/content/work')
VOICE = WORK / 'voice'
VOICE.mkdir(parents=True, exist_ok=True)
assert (DRIVE / 'voice.tar.gz').exists(), 'Upload voice.tar.gz to My Drive/eko-voice first.'
subprocess.run(['tar', 'xzf', DRIVE / 'voice.tar.gz', '-C', VOICE], check=True)
rows = [json.loads(line) for line in (VOICE / 'manifest.jsonl').read_text().splitlines() if line.strip()]
train = [r for r in rows if r['split'] == 'train']
test = [r for r in rows if r['split'] == 'test']
assert train and test, 'manifest.jsonl needs both train and test clips.'
# The trainer takes its stopping set from the end of the manifest.
random.Random(0).shuffle(train)
hours = sum(r['duration'] for r in train) / 3600
with open(WORK / 'train.jsonl', 'w') as f:
    for r in train:
        f.write(json.dumps({'audio': str(VOICE / r['audio_filepath']), 'text': r['text'],
                            'duration': r['duration']}) + '\\n')
print(f'{len(train)} training clips ({hours * 60:.1f} min), {len(test)} held-out clips')"""

BASELINE = """# 4. Baseline: the published int8 model, run by moonshine-mini's own code.
sys.path.insert(0, '/content/lib')
os.environ['XDG_DATA_HOME'] = str(WORK / 'data')
from moonshine_mini import models, score, wav
from moonshine_mini.model import Model
from moonshine_voice.lora import librispeech_eval

canary_refs, canary_waves = librispeech_eval(CANARY, 0)
voice_refs = [r['text'] for r in test]
voice_waves = [wav.read(VOICE / r['audio_filepath']) for r in test]


def measure(directory):
    model = Model(directory, threads=os.cpu_count())
    heard = [model.transcribe(w).text for w in voice_waves]
    general = [model.transcribe(w).text for w in canary_waves]
    return {'voice': round(score.wer(list(zip(voice_refs, heard))), 2),
            'librispeech': round(score.wer(list(zip(canary_refs, general))), 2)}, heard


PUBLISHED = models.download(SIZE)
base, base_heard = measure(PUBLISHED)
print(f\"Published {SIZE}: your clips {base['voice']}% WER, LibriSpeech {base['librispeech']}% WER\")"""

TRAIN = """# 5. Train. Half of every batch is general English (replay), so Tiny does not forget it.
dev = min(0.05, hours * 0.15)
subprocess.run([sys.executable, '-m', 'moonshine_voice.lora',
                '--model', f'moonshine-ai/moonshine-streaming-{SIZE}',
                '--train-manifest', WORK / 'train.jsonl',
                '--train-hours', str(hours - dev), '--dev-hours', str(dev),
                '--replay-hours', '3', '--sites', SITES, '--max-steps', str(MAX_STEPS),
                '--work-dir', WORK / 'cache', '--output-dir', WORK / 'run'], check=True)"""

EXPORT = """# 6. Export to ONNX and quantize to int8 with Moonshine's own scripts.
FLOAT, TUNED = WORK / 'float', WORK / f'{SIZE}-voice'
for d in (FLOAT, TUNED):
    shutil.rmtree(d, ignore_errors=True)
subprocess.run([sys.executable, '-m', 'moonshine_voice.lora', '--export',
                '--model', WORK / 'run' / 'adapted', '--output-dir', FLOAT,
                '--tokenizer-bin', PUBLISHED / 'tokenizer.bin'], check=True)
subprocess.run(['bash', '/content/moonshine/scripts/quantize-streaming-model.sh', FLOAT], check=True)
TUNED.mkdir()
for name in models.PUBLISHED[SIZE].files:
    shutil.copy(FLOAT / name, TUNED)"""

RESULT = """# 7. Did it help? The exported int8 files, scored exactly as in cell 4.
tuned, tuned_heard = measure(TUNED)
keep = tuned['voice'] < base['voice'] and tuned['librispeech'] <= base['librispeech'] + 0.5
print('                 base   tuned')
print(f\"your clips WER  {base['voice']:5.2f}   {tuned['voice']:5.2f}\")
print(f\"LibriSpeech WER {base['librispeech']:5.2f}   {tuned['librispeech']:5.2f}\")
print('KEEP IT' if keep else 'NOT BETTER: stay with the published model.')
for said, before, after in zip(voice_refs, base_heard, tuned_heard):
    if score.words(before) != score.words(after):
        print(f'- {said}\\n  base:  {before}\\n  tuned: {after}')"""

SAVE = """# 8. Save to Drive. A model that is not better is saved as well, marked in the result.
result = {'size': SIZE, 'keep': keep, 'base': base, 'tuned': tuned, 'train_clips': len(train),
          'test_clips': len(test), 'sites': SITES, 'gpu': torch.cuda.get_device_name(0)}
(TUNED / 'manifest.json').write_text(json.dumps(
    {'model': TUNED.name, 'quant': 'int8', 'source': 'colab/moonshine-voice-finetune.ipynb', **result,
     'files': {p.name: {'bytes': p.stat().st_size, 'sha256': models.sha256_of(p)}
               for p in sorted(TUNED.iterdir()) if p.name != 'manifest.json'}}, indent=2))
subprocess.run(['tar', 'czf', DRIVE / f'moonshine-{SIZE}-voice.tar.gz', '-C', WORK, TUNED.name], check=True)
(DRIVE / f'moonshine-{SIZE}-voice-result.json').write_text(json.dumps(result, indent=2))
print(f'Saved My Drive/eko-voice/moonshine-{SIZE}-voice.tar.gz')"""

OUTRO = """## Back on the laptop

```
mkdir -p ~/.local/share/moonshine-mini
tar xzf ~/Downloads/moonshine-tiny-voice.tar.gz -C ~/.local/share/moonshine-mini
bin/moonshine-mini bench ~/eko-voice --models tiny,tiny-voice --with-eko
```

Use it with `--model tiny-voice`, or set `MOONSHINE_MINI_MODEL=tiny-voice`.
"""


def lines(text):
    return text.strip("\n").splitlines(keepends=True)


def notebook():
    code = [INSTALL, DATA]
    for name in ("wav", "score", "model", "models"):
        source = (PACKAGE / f"{name}.py").read_text()
        code.append(f"%%writefile /content/lib/moonshine_mini/{name}.py\n{source}")
    code += [BASELINE, TRAIN, EXPORT, RESULT, SAVE]
    cells = [("markdown", INTRO), *(("code", c) for c in code), ("markdown", OUTRO)]
    return {
        "nbformat": 4,
        "nbformat_minor": 5,
        "metadata": {
            "accelerator": "GPU",
            "colab": {"provenance": [], "gpuType": "T4"},
            "kernelspec": {"name": "python3", "display_name": "Python 3"},
            "language_info": {"name": "python"},
        },
        "cells": [
            {"cell_type": kind, "id": f"cell-{i}", "metadata": {}, "source": lines(text)}
            | ({"execution_count": None, "outputs": []} if kind == "code" else {})
            for i, (kind, text) in enumerate(cells)
        ],
    }


def check(cells):
    """Compiles every code cell, with IPython's two extensions taken out."""
    for cell in cells:
        if cell["cell_type"] == "code":
            kept = [s for s in cell["source"] if not s.startswith(("!", "%%writefile "))]
            compile("".join(kept), cell["id"], "exec")


if __name__ == "__main__":
    text = json.dumps(notebook(), indent=1, ensure_ascii=False) + "\n"
    if "--check" not in sys.argv:
        NOTEBOOK.write_text(text)
    elif NOTEBOOK.read_text() != text:
        sys.exit(f"{NOTEBOOK.name} is out of date: run python3 colab/build_notebook.py")
    check(json.loads(NOTEBOOK.read_text())["cells"])
