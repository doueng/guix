# Templates

Four H13 (M1) ANEC programs, `y[256, N] = x[256, K] · Wᵀ` for K, N in
{1024, 2048}, minted by [mil-hwx-compiler](https://github.com/joshuaswarren/mil-hwx-compiler)
(MIT) at commit c7a1191 with `--target H13` and zero weights, then cut where the
weights begin: the 4 KiB ANEC header and the task stream (`tools/mint-templates.sh`).
The compiler's `apple-parity-matvec` encoder emits these four shapes as one
program each; ane-d appends weights packed in the same layout (src/pack.zig,
whose test checks the packing byte for byte against the compiler's).

| file | K | N | sha256 |
| --- | --- | --- | --- |
| m256-k1024-n1024.anec | 1024 | 1024 | 0f944772bb268436aebaf13286d63fd216bfa6625c82a7c5672202b654d42db3 |
| m256-k1024-n2048.anec | 1024 | 2048 | 234b82115afd0e89441e2c38d8e6aaceb9e5ac8ba303d9ea1d98e4e551154e2f |
| m256-k2048-n1024.anec | 2048 | 1024 | ad572e40e725d153291e921ab36776914de3bcdaf87473431342f584e07e494c |
| m256-k2048-n2048.anec | 2048 | 2048 | 581bd77b80e87ee1af0a7c34c196807b74ed0e0db9dbbea7baba0001aeff65b4 |

Tile channels: 0 the program, 3 scratch, 4 the output, 5 the input. Inputs and
outputs are dense row-major fp16 (row stride 2K and 2N bytes).
