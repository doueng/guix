# Templates

Twelve H13 (M1) ANEC programs, `y[M, N] = x[M, K] · Wᵀ` for M in {64, 128, 256}
and K, N in {1024, 2048}, minted by [mil-hwx-compiler](https://github.com/joshuaswarren/mil-hwx-compiler)
(MIT; M=256 at `c7a1191`, M=64/128 at `c19afa3` via H13 `r2rb` subset minting)
with zero weights, then cut where the weights begin: the 4 KiB ANEC header and
the task stream. `ane-d` appends weights packed in the matching H13 layout
(`src/pack.zig`, checked byte for byte against the compiler's SHA-256).

Tile channels: 0 the program, 3 scratch, 4 the output, 5 the input. Inputs and
outputs are dense row-major fp16 (row stride 2K and 2N bytes).
