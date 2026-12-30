# malm

Clojure-style systems Lisp that macro-expands in `snabb`, bidirectionally type-checks, verifies with Z3/PBT/Quint, and compiles to Zig (`lib/malm_rt.zig` runtime). Design review and benchmarks: `docs/report.html`.

```
text -> reader (spans) -> snabb macros -> bidirectional type check -> Zig / Z3 / PBT / Quint
```

## CLI (`bin/malm`)

```sh
bin/malm check FILE [--edn]
bin/malm run FILE                                            # reference interpreter
bin/malm emit FILE [--fmt]                                   # emit standalone Zig
bin/malm emit-module FILE [-I DIR] [--rt PATH | --shared-rt MOD] [--fmt] -o OUT.zig
bin/malm emit-rt -o lib/malm_rt.zig
bin/malm build FILE [--mode safe|fast|small]                 # compile via MALM_ZIG
bin/malm verify FILE [--fail-on-unknown] [--rlimit N] [--manifest-out M | --expect-manifest M]
bin/malm pbt FILE                                            # property tests
bin/malm quint FILE | emit-quint FILE
bin/malm expand FILE | map FILE [--with-verify] [--codegen]
bin/malm emit-glsl FILE | emit-bridge FILE | emit-dylib FILE | swap | watch
```

Add `--edn` to emit structured EDN on stdout. Tool overrides: `MALM_ZIG`, `MALM_Z3`, `MALM_QUINT`. See `examples/tour.malm` for syntax (fixed-width types, `defstruct` with `:invariant`, `defarray`, `defenum`, `defunion`, `deferror`, `(? T)`, `(slice T)`, `(! T E)`, `let-mut`/`&mut`, `for-range`, `defgeneric`, `^:alloc` `(buf T)`, `ns` modules).

## Test & site

```sh
bazel test --config=fast //projects/malm/...          # fast checks (see BUILD.bazel for soak/ds targets)
snabb test                                            # full Clojure test suite
MALM_PROPS=full PROPS_SCALE=20 snabb test             # property soak (MALM_PROP_SEED=N to replay)
snabb bench                                           # Malm vs hand-written Zig benchmarks
```

`site/builder.malm` compiles to wasm32 for `guix-builder`'s status page (`desktop/build/builder-site/status.bb`); rebuild with `MALM_ZIG=... snabb site/build.clj -o ../../desktop/build/builder-site/index.html`.

## Layout

`src/malm/{read,expand,check,emit,interp,smt,pbt,quint,hotswap,glsl,main}.clj` · `lib/malm_rt.zig` · `lib/{alg,ds}/` · `examples/` · `test/` · `bench/`.
