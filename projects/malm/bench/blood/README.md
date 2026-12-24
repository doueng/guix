# Blood on Guix/Asahi (T782)

Reproducible, sandboxed toolchain for github.com/anomalyco/blood v0.0.19 (linux-arm64).

    ./fetch.sh /tmp/bw            # download, sha256-verify, unpack (needs gh)
    export BLOOD_REL=/tmp/bw/rel/x
    cp -r kern /tmp/bw/kern && cd /tmp/bw/kern     # the shared dir must contain the project
    /path/to/blood-sh /tmp/bw check | test | build --opt 3 | run | bench

Why it works: `guix shell -CF` (container, no network, /home hidden, FHS loader at /lib/ld-linux-aarch64.so.1)
plus clang-toolchain@23 (CI uses clang-23). Via ld.so the sealed std-store is rejected, and clang 21 gave a
TLS link mismatch. Do not use `blood test` at the repo root or in `pkg/*` of a checkout: it builds the whole
workspace and exhausted 15 GB RAM. Copy a package out with its own package.blood (`src: "."`) instead.

- `kern/`   Blood facts-store-like kernel (ring + open-addressing table), bench_kernel, entry kern.main
- `kern.zig` identical kernel in Zig (build: zig build-exe kern.zig -OReleaseSafe; zig from virke/zig.scm)
- `pbt/`    property tests over the kernel; copy into a copy of pkg/verify (package.blood with src: ".")
