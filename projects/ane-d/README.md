# ane-d

A small inference daemon for the Apple M1's Neural Engine (ANE) under Asahi
Linux, in Zig. It runs constant-weight matrix multiplies, the bulk of a
transformer or Conformer encoder's work, on the ANE instead of the CPU, for
clients on a local socket. First client: eko's Parakeet encoder.

- **The engine, not the CPU.** Each weight matrix becomes one ANE program:
  `y[256, N] = x[256, K] · Wᵀ` for K, N in {1024, 2048}, fp16 in and out
  with fp32-class accumulation. On a 13-inch M1 a 256×2048×2048 product takes
  0.29 ms (3.7 TMAC/s); relative error against f64 is 3.4e-4, of which fp16
  output rounding alone is 2.1e-4.
- **No compiler on the machine.** Four program templates (src/templates),
  minted once by mil-hwx-compiler, carry the task streams; ane-d appends the
  client's weights packed in the engine's layout (src/pack.zig, checked byte
  for byte against the compiler's).
- **Low pinned memory via slab streaming.** Large repeating models (like eko's
  24×15 Parakeet encoder) stream through a double-buffered ping-pong slab ring
  backed by an evictable pre-packed `.anep` cache in `$XDG_CACHE_HOME/ane-d/`
  (page cache, freely reclaimed by Linux) with overlapped background prefetch
  and 4 shared bootstrap BOs. Parakeet's pinned unevictable RAM drops from
  1169 MiB to ~98 MiB (12× smaller), and cold reloads from `.anep` take ~12 ms.
  Streaming copies every weight on every pass (+~60 ms per short dictation),
  so a P0 slab request loads fully resident instead while `MemAvailable` stays
  ≥ 4.4 GiB after pinning it and the total fits `--resident-cap-mb` (1536;
  0 always streams). Under memory pressure an idle promoted model is evicted
  and reloads streaming. Pass `--slab-stream=false` to restore full-resident
  pinning for every model.
- **Multi-client ANE2 + priority scheduler.** Accepts up to 8 model slots and
  16 clients over `SOCK_SEQPACKET` (supporting both `ANE2` and legacy `ANE1` on
  the same socket), with `SO_PEERCRED` UID verification, 4-tier priority
  scheduling (`P0` realtime through `P3` background) with step-boundary
  preemption, a 480 MiB pinned memory cap (`--max-pinned-mb`), and a
  PSI/`MemAvailable`/SMC-heatpipe/battery governor (zero wakeups when idle).
- **Zero copy.** A client maps its I/O buffers and writes them in place. Where
  the driver lets a client `mmap` an exported dma-buf, each client gets only
  its own buffers' fds over `SCM_RIGHTS`; otherwise it gets the device fd and
  offsets, and so can reach every client's buffers. `open` tries it on a
  scratch buffer, because the ABI minor does not tell: upstream `omarchy-ane`
  0.5.15 (ABI 1.1) exports dma-bufs without an `mmap` op, which this repo's
  package adds (`patches/omarchy-ane-dmabuf-mmap.patch`). The `serve` log line
  says which (`client buffers=dma-buf` or `device fd`). An ANE1 client gets the
  device fd either way, since its protocol has only offsets into it.
- **ABI 1.1 calls.** With driver minor 1, the steps of a resident model go in
  one `SUBMIT_BATCH` ioctl, and `import_io_buf` takes a dma-buf from elsewhere.
  The driver refuses an import that is not one run of engine addresses: above
  64 KiB that means physically contiguous memory. On minor 0, each step is its
  own `SUBMIT` and imports answer `unsupported`.
- **Static.** Fixed tables (8 model slots, 1024 matrices/model, 16 clients,
  16 buffers/client), no heap allocations in the daemon loop.

## Use

    ane-d serve [--socket PATH] [--idle-s N] [--device PATH]
                [--slab-stream=true|false] [--max-pinned-mb N] [--resident-cap-mb N]
                [--cache-dir PATH | --no-cache]
    ane-d status [--socket PATH]
    ane-d evict [--socket PATH] [--model ID]
    ane-d probe [--device PATH | --socket PATH [--keep] [--v2] [--slab] [--preempt] [--adaptive]]

The socket is `$ANE_D_SOCKET`, else `$XDG_RUNTIME_DIR/ane-d.sock`.

A client names its model file by path, and ane-d loads it only from
`~/.local/share/eko`, `~/.local/share/ane-models`, `~/.cache/ane-d` (where the
probes write), `/gnu/store`, or `$ANE_ALLOW_DIR` in the daemon's own
environment: one more absolute directory, for tests. The file must really lie
there once symlinks are resolved; anything else is refused with status `file`.
`probe` loads a random matrix of each template shape, runs it and checks it
against the CPU, in process or through a running daemon.

## Requirements

The omarchy-ane `ane` kernel module (ABI 1, M1 family) bound to the ANE,
`/dev/accel/accel0` readable and writable by the user (group `video`).

## Protocol

SOCK_SEQPACKET, one fixed-layout little-endian record per message
(src/proto.zig), `magic` = "ANE1":

| request | carries | reply |
| --- | --- | --- |
| `load` | key, file path, matrices (offset, row bytes, kind f16/q8_0, shape, first column), buffer sizes | status, load ns, buffers (mmap offset, bytes), SCM_RIGHTS device fd |
| `run` | up to 64 steps (matrix, in buffer, out buffer) | status, engine ns |
| `status` | | resident matrices, buffers, bytes |
| `unload` | | status |

A matrix whose K or N is larger than a template splits across several:
columns into N blocks, rows of the source into K blocks with `col0` (the
client sums partial products). Inputs are 256 rows; fewer rows are zero
padding. src/client.zig is the reference client.

## Build and check

    guix shell -e '(load "zig.scm")' -- zig build --release=safe --prefix build
    ./check.sh    # unit tests, probe on the engine, daemon over a socket, idle unload

## How it works

The `ane` driver's ABI 1 has three calls: BO_INIT (a zeroed, pinned buffer
mapped into the engine's 32-bit address space, mmap-able through the
device fd), BO_FREE and SUBMIT (run one program to completion; outputs are
CPU-visible on return). A program is its task stream plus weights in tile
channel 0, a bootstrap copy of its first task descriptor, and one buffer per
tile channel it touches (3 scratch, 4 output, 5 input). SUBMIT takes BO
handles per channel, so one program runs over any input and output buffers
of the right size.
