#!/usr/bin/env python3
"""Write fine-tuned Parakeet weights into eko's Q8_0 GGUF, in place.

    gguf_patch.py ORIGINAL.gguf NEW.gguf OUT.gguf [MAX_CHANGE]

ORIGINAL is the model eko runs today (parakeet-unified-en-0.6b-Q8_0.gguf).
NEW is the fp32 GGUF that transcribe.cpp's scripts/convert-parakeet.py makes
from a .nemo. OUT is a copy of ORIGINAL with every tensor's bytes replaced by
NEW's values, quantised to the type ORIGINAL uses for that tensor (q8_0, f16
or f32). Metadata, tokenizer, tensor order and offsets stay as they were, so
eko loads OUT exactly as it loads ORIGINAL. With MAX_CHANGE, it exits with
status 3 when any tensor moved by more than that (relative L2 norm).

Gate: run it once with NEW converted from the *base* .nemo. It should report
'identical' for (nearly) every tensor; if many tensors differ, the converter
and eko's file disagree and the fine-tuned file would be wrong.
"""
import shutil
import sys

import numpy as np
from gguf import GGUFReader, GGMLQuantizationType as Q
from gguf.quants import dequantize, quantize


def as_f32(t):
    return dequantize(t.data, t.tensor_type).astype(np.float32).reshape(-1)


def encode_like(t, new):
    """NEW's values as bytes of tensor t's type and row length."""
    # Dimensions of 1 do not move a value; any other difference, a transpose
    # included, would scramble the tensor even with the same number of values.
    if [int(n) for n in new.shape if n != 1] != [int(n) for n in t.shape if n != 1]:
        sys.exit(f'{t.name}: NEW has {list(new.shape)}, eko has {list(t.shape)}')
    vals = as_f32(new).reshape(-1, int(t.shape[0]))
    if not np.isfinite(vals).all():
        sys.exit(f'{t.name}: NEW has values that are not finite')
    if t.tensor_type == Q.F32:
        raw = vals.astype('<f4')
    elif t.tensor_type == Q.F16:
        raw = vals.astype('<f2')
    else:
        raw = np.ascontiguousarray(quantize(vals, t.tensor_type))
    raw = raw.view(np.uint8).reshape(-1)
    if raw.size != int(t.n_bytes):
        sys.exit(f'{t.name}: {raw.size} bytes, eko expects {t.n_bytes}')
    return raw


def main(orig_path, new_path, out_path, max_change=None):
    orig = GGUFReader(orig_path)
    new = {t.name: t for t in GGUFReader(new_path).tensors}
    missing = [t.name for t in orig.tensors if t.name not in new]
    if missing:
        sys.exit(f'NEW lacks {len(missing)} tensors eko needs, e.g. {missing[:5]}')
    shutil.copyfile(orig_path, out_path)
    out = np.memmap(out_path, dtype=np.uint8, mode='r+')
    identical, changed, rel = 0, 0, []
    for t in orig.tensors:
        raw = encode_like(t, new[t.name])
        start = int(t.data_offset)
        before = np.asarray(out[start:start + raw.size])
        if np.array_equal(before, raw):
            identical += 1
        else:
            changed += 1
            old = as_f32(t)
            rel.append((float(np.linalg.norm(as_f32(new[t.name]) - old) / (np.linalg.norm(old) + 1e-12)), t.name))
        out[start:start + raw.size] = raw
    out.flush()
    print(f'{len(orig.tensors)} tensors: {identical} identical, {changed} changed')
    for r, name in sorted(rel, reverse=True)[:8]:
        print(f'  {name}: relative change {r:.2e}')
    worst = max((r for r, _ in rel), default=0.0)
    print(f'largest relative change: {worst:.2e}')
    if max_change is not None and worst > float(max_change):
        sys.exit(3)


if __name__ == '__main__':
    if len(sys.argv) not in (4, 5):
        sys.exit(__doc__)
    main(*sys.argv[1:])
