# Blood on Guix/Asahi

Reproducible, sandboxed toolchain for `github.com/anomalyco/blood` v0.0.19 (`linux-arm64`) vs `kern.zig`.

```sh
./fetch.sh /tmp/bw                                  # download, sha256-verify, unpack (needs gh)
export BLOOD_REL=/tmp/bw/rel/x
cp -r kern /tmp/bw/kern && cd /tmp/bw/kern          # shared dir must contain the project
/path/to/blood-sh /tmp/bw check|test|build --opt 3|run|bench
```

Runs inside `guix shell -CF` (container, FHS loader at `/lib/ld-linux-aarch64.so.1`) with `clang-toolchain@23`. Do not run `blood test` at the repo root or in `pkg/*` of a Blood checkout (exhausts RAM); copy out a single package with `src: "."`.

- `kern/` — Blood facts-store-like kernel (`package.blood`, `main.blood`, `bench_tests.blood`)
- `kern.zig` — identical Zig kernel (`zig build-exe kern.zig -OReleaseSafe`, Zig 0.17 from `projects/snabb/zig.scm`)
- `pbt/` — property tests over the kernel
