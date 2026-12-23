#!/usr/bin/env python3
"""Pack a depth-pruned Parakeet into a smaller Q8_0 GGUF for eko.

    gguf_prune_pack.py ORIGINAL.gguf NEW.gguf OUT.gguf [LAYERS]

ORIGINAL is the 24-layer model eko runs (parakeet-unified-en-0.6b-Q8_0.gguf).
NEW is the N-layer student: the fp32 GGUF transcribe.cpp's
scripts/convert-parakeet.py makes from its .nemo, layers numbered 0..N-1.
OUT holds NEW's values for encoder layers 0..N-1 and for every tensor outside
them, each in the type ORIGINAL uses for it (q8_0, f16 or f32), and
ORIGINAL's metadata and tokenizer, with two keys set to N:
parakeet.encoder.layers and stt.parakeet.encoder.n_layers (what transcribe.cpp
reads). With LAYERS, NEW must have exactly that many.

OUT appears only once complete. Its size is about 15 MB plus 30 MB a layer.
"""
import os
import re
import sys

from gguf import GGUFReader, GGUFValueType, GGUFWriter

from gguf_patch import encode_like

MAX_LAYERS = 24
KEY = 'parakeet.encoder.layers'
CONVERTER_KEY = 'stt.parakeet.encoder.n_layers'


def layer_of(name):
    m = re.match(r'enc\.blocks\.(\d+)\.', name)
    return int(m.group(1)) if m else None


def layer_count(reader, path):
    """The file's depth; its metadata, when it has any, must agree."""
    present = {layer_of(t.name) for t in reader.tensors} - {None}
    n = len(present)
    if present != set(range(n)):
        sys.exit(f'{path}: encoder layers are not numbered 0..{n - 1}: {sorted(present)}')
    if not 1 <= n <= MAX_LAYERS:
        sys.exit(f'{path}: {n} encoder layers; eko runs 1 to {MAX_LAYERS}')
    for key in (KEY, CONVERTER_KEY):
        f = reader.get_field(key)
        if f is not None and int(f.contents()) != n:
            sys.exit(f'{path}: {key} says {f.contents()}, but it holds {n} layers')
    return n


def main(orig_path, new_path, out_path, layers=None):
    if os.path.exists(out_path) and any(os.path.samefile(out_path, p) for p in (orig_path, new_path)):
        sys.exit('OUT must be a new file')
    orig, new_reader = GGUFReader(orig_path), GGUFReader(new_path)
    n, depth = layer_count(new_reader, new_path), layer_count(orig, orig_path)
    if layers is not None and n != int(layers):
        sys.exit(f'{new_path} has {n} layers, not {layers}')
    if n > depth:
        sys.exit(f'{new_path} has {n} layers, more than the {depth} of {orig_path}')
    new = {t.name: t for t in new_reader.tensors}
    keep = [t for t in orig.tensors if (layer_of(t.name) or 0) < n]
    missing = [t.name for t in keep if t.name not in new]
    if missing:
        sys.exit(f'NEW lacks {len(missing)} tensors eko needs, e.g. {missing[:5]}')

    tmp = f'{out_path}.tmp'
    w = GGUFWriter(tmp, orig.get_field('general.architecture').contents())
    w.data_alignment = orig.alignment
    for key, f in orig.fields.items():
        # The writer makes the header (GGUF.*) and the architecture itself.
        if key.startswith('GGUF.') or key in ('general.architecture', KEY, CONVERTER_KEY):
            continue
        sub = f.types[-1] if f.types[0] == GGUFValueType.ARRAY else None
        w.add_key_value(key, f.contents(), f.types[0], sub)
    w.add_uint32(KEY, n)
    w.add_uint32(CONVERTER_KEY, n)
    for t in keep:
        w.add_tensor_info(t.name, t.data.shape, t.data.dtype, int(t.n_bytes), raw_dtype=t.tensor_type)
    try:
        w.write_header_to_file()
        w.write_kv_data_to_file()
        w.write_ti_data_to_file()
        for t in keep:
            w.write_tensor_data(encode_like(t, new[t.name]))
        w.close()
        os.replace(tmp, out_path)
    finally:
        if os.path.exists(tmp):
            os.remove(tmp)
    print(f'{out_path}: {n} of {depth} encoder layers, {len(keep)} of {len(orig.tensors)} tensors, '
          f'{os.path.getsize(out_path) / 1e6:.0f} MB')


if __name__ == '__main__':
    if len(sys.argv) not in (4, 5):
        sys.exit(__doc__)
    main(*sys.argv[1:])
