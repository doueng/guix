# ane-d

Zig inference daemon for the Apple M1 Neural Engine (`/dev/accel/accel0`, `omarchy-ane` ABI 1.x) running constant-weight fp16/q8_0 matmuls over `SOCK_SEQPACKET`.

- **Templates & packing:** 12 `.anec` templates (`src/templates/`, M ∈ {64, 128, 256}, K/N ∈ {1024, 2048}) packed in `src/pack.zig`; no compiler on the machine.
- **Slab streaming & adaptive promotion:** Large repeating models stream through a ping-pong slab ring backed by an evictable `.anep` cache in `$XDG_CACHE_HOME/ane-d/`. P0 requests promote to resident while `MemAvailable` keeps `>= 4400 MiB` headroom and total pinned stays within `--resident-cap-mb` (1536; `0` always streams), evicting back to streaming under pressure.
- **Multi-client & governor:** Up to 8 model slots and 16 clients over `ANE2` (`src/proto2.zig`: `register_model`, `release_model`, `import_io_buf`, `run`, `status`, `evict`) and legacy `ANE1` (`src/proto.zig`: `load`, `run`, `status`, `unload`), with `SO_PEERCRED` UID checks, P0–P3 priority scheduling with step-boundary preemption, `--max-pinned-mb` cap (480), and a PSI/`MemAvailable`/thermal/battery governor (`src/governor_core.malm`).
- **Zero-copy I/O:** Uses per-client `dma-buf` fds over `SCM_RIGHTS` when supported (`modules/engstrand/packages/patches/omarchy-ane-dmabuf-mmap.patch`), falling back to device fd + offsets. Reference client: `src/client.zig`. Details: `docs/report.html`.

## CLI

```sh
ane-d serve [--socket PATH] [--idle-s N] [--device PATH]
            [--slab-stream=true|false] [--max-pinned-mb N] [--resident-cap-mb N]
            [--cache-dir PATH | --no-cache]
ane-d status [--socket PATH]
ane-d evict [--socket PATH] [--model ID]
ane-d probe [--device PATH | --socket PATH [--keep] [--v2] [--slab] [--preempt] [--adaptive]]
```

Socket: `$ANE_D_SOCKET` or `$XDG_RUNTIME_DIR/ane-d.sock`. Model paths are restricted (after symlink resolution) to `~/.local/share/eko`, `~/.local/share/ane-models`, `~/.cache/ane-d`, `/gnu/store`, or `$ANE_ALLOW_DIR`. Requires `/dev/accel/accel0` read/write (group `video`).

## Build & test

```sh
bazel build //projects/ane-d:ane_d              # or :ane_d_release
bazel test --config=fast //projects/ane-d/...   # unit, governor_core_pbt_test, virke_guard_test
bazel test //projects/ane-d:ane_d_hw_e2e_test   # manual, on M1 hardware
guix build -f guix.scm
```
