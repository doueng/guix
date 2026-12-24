# moonshine-mini

Moonshine speech recognition (https://github.com/moonshine-ai/moonshine) on this
laptop's CPU, with eko's command line, so the two can be swapped and compared.
Everything runs on Guix's ONNX Runtime: no pip, no venv, nothing resident.

| name | parameters | generation | download int8 / fp32 |
| --- | --- | --- | --- |
| `tiny` | 34M | v2, streaming | 45 MB / 135 MB |
| `small` | 123M | v2, streaming | 142 MB / not published |
| `base` | 58M | v1 | 63 MB / 247 MB |

## Quickstart

    ln -s /home/engstrand/guix/projects/moonshine-mini/bin/moonshine-mini ~/.local/bin/
    moonshine-mini download tiny
    moonshine-mini transcribe tests/samples/jfk.wav
    moonshine-mini bench tests/samples --models tiny --with-eko

The first command that needs the environment compiles ONNX Runtime once: Guix
has no aarch64 build of it to download, and it takes about an hour even on the remote
builder. The result is linked from `.env`, which `guix gc` leaves alone. It is built
again only when `manifest.scm` changes or you delete `.env`; `check.sh` always
follows your current Guix, so after a `guix pull` it may compile a new one.

## Commands

    moonshine-mini download [tiny|base|small] [--quant int8|fp32]
    moonshine-mini transcribe [--model NAME | --model-dir DIR] FILE.wav...
    moonshine-mini dictation start | stop [--print] | toggle
    moonshine-mini bench DIR [--models tiny,base] [--with-eko] [--all]

- **Models** live in `~/.local/share/moonshine-mini/NAME`. The float files are
  `tiny-fp32` and `base-fp32`. Any other directory there is a model too, such as
  your own `tiny-voice`. `MOONSHINE_MINI_MODEL` sets the default, else `tiny`.
- **download** checks every file against a pinned size and SHA-256, writes them
  to `manifest.json`, and replaces the old model only when all of them match.
- **transcribe** takes 16 kHz mono s16 WAV. Text goes to stdout, one line per
  file; timings and peak memory go to stderr. Audio over 30 s is cut at pauses.
- **bench** reads an eko-voice directory (`manifest.jsonl` and `wav/`) or plain
  `.wav` files. With a manifest it scores the held-out `test` clips, or every
  clip with `--all`. Each engine runs as its own process; latency is samples in
  to text out with the model already loaded, and WER counts words as eko-voice does.

## Dictation and spejare

`dictation` keeps eko's contract, so a script switches engines by changing the
program's name:

    moonshine-mini dictation start          # key press: record
    moonshine-mini dictation stop           # release: transcribe, type with wtype
    moonshine-mini dictation stop --print   # print instead; exit 4 if nothing was said
    moonshine-mini dictation toggle

For spejare voice steering, use `start` and `stop --print`. Exit 0 means the text is
on stdout, 4 means nothing was said, and 1 is an error, explained on stderr. As with
eko, a microphone that fails to open counts as nothing said; the log has the reason. The
model loads while you speak, and the session exits when the text is out. There is no
on-screen pill as in eko. One line of timings per dictation goes to
`~/.local/state/moonshine-mini/moonshine-mini.log`; what you said does not.

## Tune it to your voice

colab/moonshine-voice-finetune.ipynb takes the same `voice.tar.gz` as eko's
fine-tune: record with eko-voice's `voice.bb`, run its `pack`, and upload the file to
`My Drive/eko-voice/`. Then, from this directory:

    mkdir -p ~/colab && cp colab/moonshine-voice-finetune.ipynb ~/colab/ && cd ~/colab
    colab new -s moonshine --gpu T4
    colab drivemount -s moonshine
    colab exec -s moonshine --timeout 0 -f moonshine-voice-finetune.ipynb
    colab stop -s moonshine

It trains Tiny with Moonshine's own LoRA trainer, mixes in general English so that it
does not forget it, exports int8 ONNX, and scores base against tuned on your held-out
clips and on 200 LibriSpeech clips. Those scores come from this repository's own
runtime code. For Small, set `SIZE` in cell 2. Base is v1, which the trainer does not
support. Then download `moonshine-tiny-voice.tar.gz` from Drive and:

    tar xzf ~/Downloads/moonshine-tiny-voice.tar.gz -C ~/.local/share/moonshine-mini
    moonshine-mini bench ~/eko-voice --models tiny,tiny-voice --with-eko

The notebook has not been run on Colab yet. `check.sh` only shows that its cells compile
and that it carries the current runtime code, so read the first run's output closely.

Edit colab/build_notebook.py, not the notebook, and run it to regenerate.

## Check

    bazel test --config=fast //projects/moonshine-mini/...   # from /home/engstrand/guix
    ./check.sh                                               # from this directory

The Bazel tests take seconds: syntax, the notebook, and the command line's exit codes
where no model is needed. They use plain Python, so the properties run only in check.sh.

Properties run on real ONNX Runtime sessions over small generated graphs of both
model shapes, on real processes and sockets, and on Moonshine's own weights where
installed. The output starts with a seed: `PROPS_SEED=N ./check.sh` replays it, and
`PROPS_SCALE=20 ./check.sh` is a soak.
