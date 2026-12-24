#!/usr/bin/env bash
# Re-mints src/templates/*.anec with mil-hwx-compiler
# (https://github.com/joshuaswarren/mil-hwx-compiler, MIT, built with its
# scripts/verify-linux-compiler.sh) and prints the packed-weight hashes
# src/pack.zig's test expects. ane-d itself never runs a compiler.
#   MIL_HWXC=/path/to/mil-hwxc tools/mint-templates.sh
# Needs python3 with NumPy.
set -euo pipefail
cd "$(dirname "$0")/.."
hwxc=${MIL_HWXC:?set MIL_HWXC to a built mil-hwxc}
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
python3 - "$hwxc" "$work" src/templates <<'PY'
import hashlib, struct, subprocess, sys
from pathlib import Path
import numpy as np
hwxc, work, out = sys.argv[1], Path(sys.argv[2]), Path(sys.argv[3])
MIL = '''program(1.3)
[buildInfo = dict<string, string>({{}})]
{{
  func main<ios18>(tensor<fp16, [256, {k}]> x) {{
    bool tx = const()[name = string("tx"), val = bool(false)];
    bool ty = const()[name = string("ty"), val = bool(true)];
    tensor<fp16, [{n}, {k}]> W = const()[name = string("W"), val = tensor<fp16, [{n}, {k}]>(BLOBFILE(path = string("@model_path/weights.bin"), offset = uint64(64)))];
    tensor<fp16, [256, {n}]> y = matmul(x = x, y = W, transpose_x = tx, transpose_y = ty)[name = string("y")];
  }} -> (y);
}}
'''
def compile(k, n, w, tag):
    d = work / f'{tag}-{k}-{n}'
    (d / 'models').mkdir(parents=True)
    hdr = bytearray(128)
    struct.pack_into('<IIQQ', hdr, 64, 0xDEADBEEF, 1, w.nbytes, 128)
    (d / 'models' / 'weights.bin').write_bytes(bytes(hdr) + w.tobytes())
    (d / 'model.mil').write_text(MIL.format(k=k, n=n))
    subprocess.run([hwxc, '--target', 'H13', '--mil', d / 'model.mil', '--model-root', d / 'models',
                    '--output', d / 'pkg'], check=True, capture_output=True)
    raw = (d / 'pkg' / 'program-0.anec').read_bytes()
    tsk = struct.unpack_from('<Q', raw, 16)[0]
    cut = 0x1000 + ((tsk + 15) & ~15)
    assert len(raw) == cut + k * n * 2
    return raw, cut
for k, n in ((1024, 1024), (1024, 2048), (2048, 1024), (2048, 2048)):
    raw, cut = compile(k, n, np.zeros((n, k), np.float16), 'zero')
    assert not any(raw[cut:])
    (out / f'm256-k{k}-n{n}.anec').write_bytes(raw[:cut])
    bits = ((np.arange(n, dtype=np.uint32)[:, None] * 31 + np.arange(k, dtype=np.uint32)[None, :] * 7) % 0x7800).astype(np.uint16)
    raw, cut = compile(k, n, bits.view(np.float16), 'pattern')
    print(f'm256-k{k}-n{n}: {cut} bytes kept; packed pattern sha256 {hashlib.sha256(raw[cut:]).hexdigest()}')
PY
