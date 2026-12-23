#!/usr/bin/env python3
"""Tune or shrink Parakeet to your voice on a GPU: the steps of
eko-distill-pruned.ipynb, each its own process, so what pip installs never
meets the packages the notebook's kernel already loaded.

    train.py data VOICE_DIR WORK HOURS        manifests of your clips, and HOURS of
                                              LibriSpeech to replay
    train.py label BASE.nemo WORK             the base model's transcripts of the replay
    train.py score MODEL.nemo WORK OUT.json   WER on your held-out clips and on
                                              LibriSpeech test-clean
    train.py fit BASE.nemo WORK OUT.nemo MODE LAYERS EPOCHS LR BATCH
    train.py gate BASE.json NEW.json MODE     exits 3 unless NEW is worth keeping

MODE finetune trains all the encoder layers on your clips and the replay.
MODE distill keeps LAYERS of them, spread evenly from the first to the last,
and trains those on the same data with two losses: RNN-T on the transcripts,
and the squared distance between each kept layer's output and what the frozen
full-depth teacher has at that point.

LibriSpeech is capitals without punctuation, which eko must not learn, so the
replay is labelled by the base model and its own transcripts are used only to
score.
"""
import json
import os
import re
import subprocess
import sys

# How much worse than the base model general English may get, in points of WER.
MAX_LIBRISPEECH_LOSS = 0.5
# Your clips' share of each epoch, repeated at most MAX_REPEATS times to reach it.
VOICE_SHARE = 0.25
MAX_REPEATS = 8
DISTILL_WEIGHT = 10.0


def kept_layers(depth, n):
    """Which N of DEPTH layers a pruned model starts from."""
    if not 1 <= n <= depth:
        sys.exit(f'cannot keep {n} of {depth} encoder layers')
    return [round(i * (depth - 1) / max(n - 1, 1)) for i in range(n)]


def teacher_targets(kept, depth):
    """For each kept layer the teacher layer whose output it should give: the
    last one before the next kept layer, so it also learns the work of the
    layers dropped after it."""
    return [nxt - 1 for nxt in kept[1:]] + [depth - 1]


def verdict(base, new, mode):
    """Why NEW should not replace BASE; empty when it should."""
    why = []
    if mode == 'finetune' and new['you'] >= base['you']:
        why.append(f"your clips did not improve: {base['you']} -> {new['you']}% WER")
    # A smaller model is worth having for its speed alone.
    if mode == 'distill' and new['you'] > base['you']:
        why.append(f"your clips got worse: {base['you']} -> {new['you']}% WER")
    if new['librispeech'] > base['librispeech'] + MAX_LIBRISPEECH_LOSS:
        why.append(f"LibriSpeech lost more than {MAX_LIBRISPEECH_LOSS} points: "
                   f"{base['librispeech']} -> {new['librispeech']}% WER")
    return why


def read_manifest(path):
    with open(path) as f:
        return [json.loads(line) for line in f if line.strip()]


def write_manifest(path, rows):
    # Complete or absent: a rerun skips the steps whose manifest exists.
    with open(f'{path}.tmp', 'w') as f:
        for r in rows:
            f.write(json.dumps({k: r[k] for k in ('audio_filepath', 'duration', 'text')}) + '\n')
    os.replace(f'{path}.tmp', path)
    print(f"{path}: {len(rows)} clips, {sum(r['duration'] for r in rows) / 60:.1f} min", flush=True)


def spread(items, n):
    """At most N of ITEMS, evenly spaced, so they cover every speaker."""
    return items if n >= len(items) else [items[i * len(items) // n] for i in range(n)]


def librispeech(work, split):
    import soundfile as sf
    root = f'{work}/LibriSpeech/{split}'
    if not os.path.exists(f'{root}.done'):
        url = f'https://www.openslr.org/resources/12/{split}.tar.gz'
        subprocess.run(f'set -o pipefail; curl -fsSL --retry 5 {url} | tar xz -C {work}', shell=True, check=True,
                       executable='/bin/bash')
        open(f'{root}.done', 'w').close()
    rows = []
    for d, _, files in sorted(os.walk(root)):
        for name in files:
            if name.endswith('.trans.txt'):
                for line in open(f'{d}/{name}'):
                    uid, text = line.strip().split(' ', 1)
                    path = f'{d}/{uid}.flac'
                    rows.append({'audio_filepath': path, 'duration': sf.info(path).duration, 'text': text})
    return rows


def data(voice, work, hours):
    hours = float(hours)
    rows = [{**r, 'audio_filepath': os.path.abspath(f"{voice}/{r['audio_filepath']}")}
            for r in read_manifest(f'{voice}/manifest.jsonl')]
    for split in ('train', 'test'):
        chosen = [r for r in rows if r['split'] == split]
        if not chosen:
            sys.exit(f'{voice}/manifest.jsonl has no {split} clips; voice.bb record or import some')
        write_manifest(f'{work}/{split}.json', chosen)
    if not os.path.exists(f'{work}/librispeech.json'):
        write_manifest(f'{work}/librispeech.json', spread(librispeech(work, 'test-clean'), 200))
    replay = f'{work}/replay-unlabelled.json'
    if not os.path.exists(replay):
        # dev-clean is 5.4 h in 340 MB; train-clean-100 is 100 h in 6.3 GB.
        rows = [r for r in librispeech(work, 'dev-clean' if hours <= 5 else 'train-clean-100') if r['duration'] <= 20]
        mean = sum(r['duration'] for r in rows) / len(rows)
        write_manifest(replay, spread(rows, int(hours * 3600 / mean)) if hours > 0 else [])


def restore(nemo):
    import torch
    from nemo.collections.asr.models import ASRModel
    return ASRModel.restore_from(nemo, map_location='cuda' if torch.cuda.is_available() else 'cpu')


def transcribe(model, rows):
    import torch
    if not rows:
        return []
    model.eval()
    with torch.inference_mode():
        out = model.transcribe([r['audio_filepath'] for r in rows], batch_size=16, verbose=False)
    if isinstance(out, tuple):
        out = out[0]
    return [getattr(o, 'text', o) for o in out]


def label(nemo, work):
    if os.path.exists(f'{work}/replay.json'):
        return
    rows = read_manifest(f'{work}/replay-unlabelled.json')
    heard = transcribe(restore(nemo), rows)
    write_manifest(f'{work}/replay.json', [{**r, 'text': t} for r, t in zip(rows, heard) if t.strip()])


def norm(s):
    return ' '.join(re.sub(r"[^a-z0-9' ]+", ' ', s.lower()).split())


def score(nemo, work, out):
    import jiwer
    model = restore(nemo)
    result = {}
    for key, name in (('you', 'test'), ('librispeech', 'librispeech')):
        # A clip with no words left after norm has no WER.
        rows = [r for r in read_manifest(f'{work}/{name}.json') if norm(r['text'])]
        heard = transcribe(model, rows)
        result[key] = round(100 * jiwer.wer([norm(r['text']) for r in rows], [norm(h) for h in heard]), 2)
        if key == 'you':
            result['heard'] = [[r['text'], h] for r, h in zip(rows, heard)]
    result['layers'] = len(model.encoder.layers)
    result['parameters'] = sum(p.numel() for p in model.parameters())
    with open(out, 'w') as f:
        json.dump(result, f, indent=1)
    print(f"{nemo}: {result['layers']} layers, your clips {result['you']}% WER, "
          f"LibriSpeech {result['librispeech']}% WER")


def prune(model, kept):
    import torch
    from omegaconf import open_dict
    enc = model.encoder
    enc.layers = torch.nn.ModuleList(enc.layers[i] for i in kept)
    enc.layer_drop_probs = [enc.layer_drop_probs[i] for i in kept]
    enc.n_layers = len(kept)
    with open_dict(model.cfg):
        model.cfg.encoder.n_layers = len(kept)


def distill_from(model, teacher, targets):
    """Adds the distance to TEACHER to the loss of MODEL's own training step."""
    import torch
    seen = {'student': {}, 'teacher': {}}

    def keep(who, key):
        def hook(_module, _args, out):
            seen[who][key] = out
        return hook

    for i, (layer, t) in enumerate(zip(model.encoder.layers, targets)):
        layer.register_forward_hook(keep('student', i))
        teacher.encoder.layers[t].register_forward_hook(keep('teacher', i))
    # The features before SpecAugment: the student learns to hear through the
    # masking what the teacher hears without it.
    model.preprocessor.register_forward_hook(keep('student', 'features'))
    teacher.requires_grad_(False)
    rnnt_only = model.add_auxiliary_losses

    def with_distance(loss, *args, **kwargs):
        features, length = seen['student'].pop('features')
        teacher.eval()
        with torch.no_grad():
            _, frames = teacher.encoder(audio_signal=features, length=length)
        distances = []
        for i in range(len(targets)):
            s, t = seen['student'].pop(i).float(), seen['teacher'].pop(i).float()
            real = (torch.arange(t.shape[1], device=t.device)[None] < frames[:, None])[..., None]
            distances.append((((s - t) ** 2) * real).sum() / ((t ** 2) * real).sum())
        distance = distances[-1] + sum(distances) / len(distances)
        model.log('distance', distance.detach(), prog_bar=True)
        return rnnt_only(loss, *args, **kwargs) + DISTILL_WEIGHT * distance

    model.add_auxiliary_losses = with_distance


def fit(nemo, work, out, mode, layers, epochs, lr, batch):
    import lightning.pytorch as pl
    import torch
    from omegaconf import OmegaConf
    pl.seed_everything(822)
    torch.set_float32_matmul_precision('high')
    model = restore(nemo)
    if mode == 'distill':
        depth = len(model.encoder.layers)
        kept = kept_layers(depth, int(layers))
        teacher = restore(nemo)
        prune(model, kept)
        distill_from(model, teacher, teacher_targets(kept, depth))
        print(f'student starts from teacher layers {kept}')

    mine, replay = read_manifest(f'{work}/train.json'), read_manifest(f'{work}/replay.json')
    seconds = [sum(r['duration'] for r in rows) for rows in (mine, replay)]
    repeats = max(1, min(MAX_REPEATS, round(VOICE_SHARE / (1 - VOICE_SHARE) * seconds[1] / seconds[0])))
    write_manifest(f'{work}/fit.json', mine * repeats + replay)

    gpu = torch.cuda.is_available()
    precision = 'bf16-mixed' if gpu and torch.cuda.is_bf16_supported() else '16-mixed' if gpu else '32-true'
    trainer = pl.Trainer(devices=1, accelerator='gpu' if gpu else 'cpu', max_epochs=int(epochs), precision=precision,
                         logger=False, enable_checkpointing=False, num_sanity_val_steps=0, limit_val_batches=0,
                         gradient_clip_val=1.0, log_every_n_steps=20,
                         callbacks=[pl.callbacks.TQDMProgressBar(refresh_rate=20)])
    model.set_trainer(trainer)
    model.setup_training_data(OmegaConf.create({
        'manifest_filepath': f'{work}/fit.json', 'sample_rate': 16000, 'batch_size': int(batch), 'shuffle': True,
        'num_workers': 2, 'pin_memory': True, 'max_duration': 40, 'min_duration': 0.1, 'trim_silence': False,
        'use_lhotse': False}))
    steps = len(model._train_dl) * int(epochs)
    model.setup_optimization(OmegaConf.create({
        'name': 'adamw', 'lr': float(lr), 'betas': [0.9, 0.98], 'weight_decay': 1e-3,
        'sched': {'name': 'CosineAnnealing', 'warmup_steps': min(500, steps // 10 + 1), 'max_steps': steps,
                  'min_lr': 1e-6}}))
    # restore_from leaves the model in eval mode, and Lightning keeps the mode it finds.
    model.train()
    trainer.fit(model)
    model.save_to(out)
    print(f'{out}: {len(model.encoder.layers)} layers after {trainer.global_step} steps')


def gate(base_path, new_path, mode):
    base, new = (json.load(open(p)) for p in (base_path, new_path))
    print('                  base     new')
    for key, name in (('you', 'your clips'), ('librispeech', 'LibriSpeech')):
        print(f'{name:12} {base[key]:8.2f}% {new[key]:6.2f}%')
    print('\nWhat changed on your clips (said / base / new):')
    for (said, b), (_, n) in zip(base['heard'], new['heard']):
        if norm(b) != norm(n):
            print(f'- {said}\n  base: {b}\n  new:  {n}')
    why = verdict(base, new, mode)
    print('\nKEEP IT' if not why else '\nNOT GOOD ENOUGH: ' + '; '.join(why))
    sys.exit(3 if why else 0)


COMMANDS = {'data': (data, 3), 'label': (label, 2), 'score': (score, 3), 'fit': (fit, 8), 'gate': (gate, 3)}

if __name__ == '__main__':
    command, arity = COMMANDS.get((sys.argv + [''])[1], (None, 0))
    args = sys.argv[2:]
    modes = {'fit': 3, 'gate': 2}
    if command is None or len(args) != arity or (
            sys.argv[1] in modes and args[modes[sys.argv[1]]] not in ('finetune', 'distill')):
        sys.exit(__doc__)
    command(*args)
