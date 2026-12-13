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
- **Loaded when needed, gone when idle.** A client names a file (a GGUF, say)
  and where each matrix lives in it (fp16 or Q8_0 rows); ane-d maps it, packs
  every matrix into buffer objects on 4 threads and keeps them until
  `--idle-s` (60 s) pass unused. Idle, it pins nothing; reloading takes
  about 0.3 s while the file is in the page cache.
- **Zero copy.** The load reply passes the device fd (SCM_RIGHTS) and the
  mmap offsets of the client's I/O buffers; the client writes inputs and reads
  outputs in the memory the engine uses. A run is one message with up to 64
  steps.
- **Static.** Fixed tables (512 matrices, 16 buffers, 8 clients), no heap;
  the kernel owns the pages.

## Use

    ane-d serve [--socket PATH] [--idle-s N] [--device PATH]
    ane-d status [--socket PATH]
    ane-d probe [--device PATH | --socket PATH [--keep]]

The socket is `$ANE_D_SOCKET`, else `$XDG_RUNTIME_DIR/ane-d.sock`.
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
