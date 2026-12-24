#!/usr/bin/env python3
"""Tests gguf_patch.py and gguf_prune_pack.py without a GPU or a trained model.

    test_patch.py props [CASES]            random small GGUFs, packed and compared
    test_patch.py student MODEL OUT N      stand-in for a distilled model: the N layers
                                           of MODEL it would start from, renumbered 0..N-1
    test_patch.py same-layers MODEL PACKED PACKED holds exactly the bytes of the
                                           layers `student` took from MODEL
    test_patch.py unpruned MODEL WORKDIR   MODEL to fp32 and back is MODEL (3 GB of disk)

The promise: a value that training did not change comes back as the byte it
was, under the right name, and a file that does not fit is refused with
nothing written. $PROP_SEED replays a failure.
"""
import contextlib
import filecmp
import io
import os
import random
import sys
import tempfile

import numpy as np
from gguf import GGMLQuantizationType as Q
from gguf import GGUFReader, GGUFValueType, GGUFWriter
from gguf.quants import quantize

import gguf_patch
import gguf_prune_pack as pack
from train import kept_layers

DEPTH_KEYS = (pack.KEY, pack.CONVERTER_KEY)


def renamed(name, new_index):
    return '.'.join(['enc', 'blocks', str(new_index), *name.split('.')[3:]])


def write(path, tensors, metadata):
    """tensors: (name, array of file bytes or floats, type)."""
    w = GGUFWriter(path, 'parakeet')
    for key, val, vtype, sub in metadata:
        w.add_key_value(key, val, vtype, sub)
    for name, data, ttype in tensors:
        w.add_tensor(name, data, raw_dtype=ttype)
    w.write_header_to_file()
    w.write_kv_data_to_file()
    w.write_tensors_to_file()
    w.close()


def metadata_of(reader):
    return {k: (f.types, f.contents()) for k, f in reader.fields.items()
            if not k.startswith('GGUF.') and k not in DEPTH_KEYS}


def raw(t):
    return t.tensor_type, list(t.shape), t.data.tobytes()


def check_packed(orig, out, kept):
    """OUT is ORIG's layers `kept`, byte for byte, and everything else."""
    want = {}
    for t in orig.tensors:
        layer = pack.layer_of(t.name)
        if layer is None:
            want[t.name] = raw(t)
        elif layer in kept:
            want[renamed(t.name, kept.index(layer))] = raw(t)
    got = {t.name: raw(t) for t in out.tensors}
    assert got.keys() == want.keys(), got.keys() ^ want.keys()
    for name in want:
        assert got[name] == want[name], f'{name} is not the bytes it was made from'
    assert metadata_of(out) == metadata_of(orig), 'metadata changed'
    for key in DEPTH_KEYS:
        assert out.get_field(key).contents() == len(kept), key


def random_tensor(r, rng):
    ttype = r.choice([Q.Q8_0, Q.F16, Q.F32])
    shape = (r.choice([1, 2, 5]), 32 * r.choice([1, 2, 3])) if ttype == Q.Q8_0 else r.choice(
        [(1,), (7,), (3, 5), (2, 1, 9)])
    # A Q8_0 block's scale is an f16: below 1e-5 it underflows to 0 and the
    # block has no values left to keep (the real weights sit far above).
    scale = r.choice([0.0, 1e-5 if ttype == Q.Q8_0 else 1e-6, 1.0, 1e3])
    return ttype, (rng.standard_normal(shape) * scale).astype(np.float32)


def random_metadata(r):
    menu = [('u', r.choice([0, 1, 2**32 - 1]), GGUFValueType.UINT32, None),
            ('i', r.choice([-1, 0, -2**31]), GGUFValueType.INT32, None),
            ('f', r.choice([0.0, 9.999999747378752e-06]), GGUFValueType.FLOAT32, None),
            ('b', r.random() < 0.5, GGUFValueType.BOOL, None),
            ('s', r.choice(['', 'mel', '\u2581é "']), GGUFValueType.STRING, None),
            ('tokens', r.choices(['\u2581the', '', '<0x0A>', 's\n'], k=r.randint(1, 40)), GGUFValueType.ARRAY,
             GGUFValueType.STRING),
            ('ints', [r.randint(-9, 9) for _ in range(r.randint(1, 40))], GGUFValueType.ARRAY, GGUFValueType.INT32)]
    return [m for m in menu if r.random() < 0.6]


def refused(call):
    try:
        with contextlib.redirect_stdout(io.StringIO()):
            call()
    except SystemExit as e:
        return e.code not in (None, 0)
    return False


FAULTS = ['missing tensor', 'gap in the layers', 'gap in ORIGINAL', 'metadata lies', 'wrong LAYERS',
          'deeper than ORIGINAL', 'wrong shape', 'not finite', 'OUT is ORIGINAL']


def one_case(r, d, reached):
    rng = np.random.default_rng(r.getrandbits(32))
    depth = r.choice([1, 2, 12, 23, 24])
    n = r.choice([1, depth, r.randint(1, depth)])
    kept = sorted(r.sample(range(depth), n))
    fault = r.choice(FAULTS) if r.random() < 0.4 else None
    per_layer = [(f'w{i}.weight', *random_tensor(r, rng)) for i in range(r.randint(1, 4))]
    names = [(f'enc.blocks.{layer}.{name}', ttype, vals + np.float32(layer))
             for layer in range(depth) for name, ttype, vals in per_layer]
    names += [(f'{p}.weight', *random_tensor(r, rng)) for p in ['pred.embed', 'joint.out', 'enc.pre_encode.out']]
    if r.random() < 0.5:
        r.shuffle(names)
    orig_path, new_path, out_path = f'{d}/orig.gguf', f'{d}/new.gguf', f'{d}/out.gguf'
    layers_key = (pack.CONVERTER_KEY, depth, GGUFValueType.UINT32, None)
    tensors = [(name, vals if t == Q.F32 else quantize(vals, t), t) for name, t, vals in names]
    metadata = random_metadata(r) + [layers_key]
    write(orig_path, tensors, metadata)
    orig = GGUFReader(orig_path)

    fp32 = r.random() < 0.7
    student = []
    for t in orig.tensors:
        layer = pack.layer_of(t.name)
        if layer is not None and layer not in kept:
            continue
        name = t.name if layer is None else renamed(t.name, kept.index(layer))
        data = gguf_patch.as_f32(t).reshape([int(x) for x in reversed(t.shape)]) if fp32 else np.array(t.data)
        student.append((name, data, Q.F32 if fp32 else t.tensor_type))
    says, layers, target = n, r.choice([None, str(n)]), out_path
    if fault == 'missing tensor':
        student.pop(next(i for i, s in enumerate(student) if s[0] == 'joint.out.weight'))
    elif fault == 'gap in the layers':
        student = [(renamed(s[0], pack.layer_of(s[0]) + 1), *s[1:]) if (pack.layer_of(s[0]) or -1) == n - 1 or
                   (n == 1 and pack.layer_of(s[0]) == 0) else s for s in student]
    elif fault == 'gap in ORIGINAL':
        # Its layer 0 is numbered `depth`, so the count still agrees. Written
        # beside and moved, as `orig` still maps the old file.
        write(f'{d}/gap.gguf', [(renamed(t[0], depth) if pack.layer_of(t[0]) == 0 else t[0], *t[1:])
                                for t in tensors], metadata)
        os.replace(f'{d}/gap.gguf', orig_path)
    elif fault == 'metadata lies':
        says = n + 1
    elif fault == 'wrong LAYERS':
        layers = str(n + 1)
    elif fault == 'deeper than ORIGINAL':
        extra = [s for s in student if pack.layer_of(s[0]) == 0]
        student += [(renamed(s[0], i), *s[1:]) for i in range(n, depth + 1) for s in extra]
        says, layers = depth + 1, None
    elif fault == 'wrong shape':
        i = next(i for i, s in enumerate(student) if s[0] == 'joint.out.weight')
        joint = next(t for t in orig.tensors if t.name == 'joint.out.weight')
        want = [int(x) for x in joint.shape if x != 1]
        # `joint.shape` is innermost first, so as a numpy shape it is the
        # transpose: as many values in another order.
        transposed = want != want[::-1]
        student[i] = (student[i][0], np.zeros(want if transposed else [*want, 2], np.float32), Q.F32)
        reached.add('transposed' if transposed else 'another size')
    elif fault == 'not finite':
        i = next(i for i, s in enumerate(student) if s[0] == 'joint.out.weight')
        student[i] = (student[i][0], np.full_like(gguf_patch.as_f32(next(
            t for t in orig.tensors if t.name == 'joint.out.weight')), np.nan), Q.F32)
    elif fault == 'OUT is ORIGINAL':
        target = orig_path
    write(new_path, student, [(pack.CONVERTER_KEY, says, GGUFValueType.UINT32, None)])
    before = open(orig_path, 'rb').read()

    if fault:
        assert refused(lambda: pack.main(orig_path, new_path, target, layers)), f'accepted: {fault}'
        assert sorted(os.listdir(d)) == ['new.gguf', 'orig.gguf'], f'left behind: {os.listdir(d)}'
        reached.add(fault)
    else:
        with contextlib.redirect_stdout(io.StringIO()):
            pack.main(orig_path, new_path, out_path, layers)
        check_packed(orig, GGUFReader(out_path), kept)
        reached.add('pruned' if n < depth else 'full depth')
        if n == depth:
            with contextlib.redirect_stdout(io.StringIO()):
                gguf_patch.main(orig_path, new_path, f'{d}/patched.gguf', 1e-9)
            assert filecmp.cmp(orig_path, f'{d}/patched.gguf', shallow=False), 'gguf_patch changed the file'
    assert open(orig_path, 'rb').read() == before, 'ORIGINAL was written to'
    return f'depth {depth}, kept {kept}, fp32 {fp32}, fault {fault}'


def props(cases):
    seed = int(os.environ.get('PROP_SEED', '822'))
    reached = set()
    for case in range(cases):
        r = random.Random(f'{seed}/{case}')
        with tempfile.TemporaryDirectory() as d:
            try:
                one_case(r, d, reached)
            except BaseException:
                print(f'case {case} of PROP_SEED={seed}', file=sys.stderr)
                raise
    missed = {*FAULTS, 'transposed', 'another size', 'pruned', 'full depth'} - reached
    assert not missed, f'never reached: {missed}'
    print(f'ok: {cases} GGUFs packed or refused')


def student(model, out, n):
    r, n = GGUFReader(model), int(n)
    kept = kept_layers(pack.layer_count(r, model), n)
    tensors = [(t.name if layer is None else renamed(t.name, kept.index(layer)), t.data, t.tensor_type)
               for t in r.tensors for layer in [pack.layer_of(t.name)] if layer is None or layer in kept]
    write(out, tensors, [(pack.CONVERTER_KEY, n, GGUFValueType.UINT32, None)])
    print(f'{out}: layers {kept}')


def same_layers(model, packed):
    orig, out = GGUFReader(model), GGUFReader(packed)
    n = pack.layer_count(out, packed)
    check_packed(orig, out, kept_layers(pack.layer_count(orig, model), n))
    print(f'ok: {n} layers, byte for byte')


def unpruned(model, workdir):
    r = GGUFReader(model)
    fp32, back = f'{workdir}/fp32.gguf', f'{workdir}/back.gguf'
    w = GGUFWriter(fp32, 'parakeet')
    for t in r.tensors:
        w.add_tensor_info(t.name, [int(x) for x in reversed(t.shape)], np.dtype(np.float32), int(t.n_elements) * 4)
    w.write_header_to_file()
    w.write_kv_data_to_file()
    w.write_ti_data_to_file()
    for t in r.tensors:
        w.write_tensor_data(gguf_patch.as_f32(t))
    w.close()
    gguf_patch.main(model, fp32, back, 1e-9)
    assert filecmp.cmp(model, back, shallow=False), 'fp32 and back is not the same file'
    print('ok: the same file')


if __name__ == '__main__':
    cmd, args = (sys.argv + [''])[1], sys.argv[2:]
    if cmd == 'props' and len(args) < 2:
        props(int(args[0]) if args else 150)
    elif (cmd, len(args)) in (('student', 3), ('same-layers', 2), ('unpruned', 2)):
        {'student': student, 'same-layers': same_layers, 'unpruned': unpruned}[cmd](*args)
    else:
        sys.exit(__doc__)
