---
name: malm
description: "Quick reference for writing, inspecting, and verifying .malm modules: CLI flags (check, emit-module, verify, quint, map), type/ownership syntax (^&mut, ^(? T), ^(! T E), slices), Z3 contracts, defmachine + Quint, and common E1xx/E2xx pitfalls."
created-because: "Observed in 14-day Worker trace audit (super-W951/T710, super-W952/T711): Malm-user Workers spent 8-12 turns grepping projects/malm/src/malm/*.clj and README.md to recover defmachine, verify, and quint syntax, while invoking malm map only once across 649 runs."
retire-when: "Malm CLI ships built-in concise reference output (`malm --help` / `malm doc`) or 30 days pass with Workers no longer grepping projects/malm/src/malm/*.clj to write .malm files."
---

# Malm Quick Reference

Use `(outline "path.malm")` for a fast line-numbered map of types, signatures, contracts, and machines, or `projects/malm/bin/malm map FILE [--with-verify]` for the checked EDN ledger. Avoid grepping `projects/malm/src/malm/*.clj` for syntax.

## 1. CLI (`projects/malm/bin/malm`)

Add `--edn` after `FILE` on any command for a single structured EDN result map on stdout.

```sh
bin/malm check FILE [--edn]                     # type-check (reports all broken defns at once)
bin/malm map FILE [--with-verify]               # EDN ledger: structs, fns, effects, calls, Z3 status
bin/malm expand FILE                            # core forms after macros and sugar
bin/malm emit-module FILE -o OUT.zig [--shared-rt malm_rt] [--fmt] [--proved-elide]
bin/malm verify FILE [--only PREFIX] [--rlimit N] [--fail-on-unknown] \
                     [--manifest] [--manifest-out m.edn] [--expect-manifest m.edn]
bin/malm pbt FILE [--only PREFIX]               # 100-trial PBT + SMT reach witness solving
bin/malm quint FILE                             # Tier 1 PBT + Tier 2 inductive SMT + Tier 3 Quint on defmachine
bin/malm emit-quint FILE [-o OUT.qnt]           # emit standalone Quint module
bin/malm run FILE                               # reference interpreter (exact trap semantics)
bin/malm build FILE [-o OUT] [--mode safe|fast|small]
```

- `-I DIR` adds module search roots.
- `MALM_CACHE_DIR` caches `PROVED` Z3 verdicts per function hash (`--no-cache` bypasses).
- `MALM_ZIG` selects Zig when `zig` is not on `PATH` (default rlimit: 40M steps via `MALM_Z3_RLIMIT`).

## 2. Types, Ownership, and Modules

- **Primitives:** `i8 i16 i32 i64 u8 u16 u32 u64 usize bool f32 f64 void`. Typed literal suffixes: `0usize`, `1u8`, `11.0f32`, `0i64`. Untyped literals infer from expected type and must fit (`E201`).
- **Type tags (`^T`)** stand ONLY on a `defn` name, parameter, or `let`/`loop` binding name (`E218` elsewhere). Convert explicitly with `(as T x)` (checked) or `(trunc T x)` (low bits).
- **Composite types:**
  - `(defconst ^u8 NAME 1u8)`
  - `(defenum Kind u8 [:a :b])` — match exhaustively (`E229`): `(match e :a x :b y)`
  - `(defunion Msg [:ping] [:val u32])` — construct `:ping` or `[:val 7]`; match `[:val x] ...`
  - `(deferror Err [:Full :Bad])` — error union `^(! T Err)` with `(ok v)` / `(ok)` for void, `(err :Full)`, `(try! r)` (requires enclosing fn to return `(! _ Err)`), or `(match r [:ok x] ... [:err e] ...)`. Never drop an error/error-union as a statement (`E233`).
  - `^(? T)` optional: `nil`, `(some v)`, `(or-else e fb)`, `(if-some [x e] t f)`. No nested optionals.
  - `^(slice T)` read-only view (`(len s)`, `(aget s i)`, `(subslice s lo hi)`). Never return or store a slice in a struct/array/union (`E227`).
  - `(defarray Arr 64 Elem)` — `(uninit Arr)` or `(array-repeat Arr default)`.
  - `(defstruct S [^u32 x ^bool ok] {:invariant [...] :defaults {...} :methods {:zigName fn-name}})`
- **Mutation & borrowing:**
  - `(let-mut [x init] ...)` + `(set! (. x :f) v)` or `(set! (aget a i) v)` (`E223` on immutable).
  - `^(&mut S) self` passes caller's `let-mut` by Zig `*S` pointer. Cannot pass same root twice or alias alongside a read arg (`E225`).
  - `(let [r (aget-ref a i)] ...)` borrows an array element in place (`*const`); freezes root `a` against writes while `r` is in scope (`E234`).
- **Allocation:** `^:alloc` is viral (`E230`); `(alloc T n)` returns `(? (buf T))`; `(free! b)`.
- **Imports:** `(use "other.malm" :as o :zig "other_malm.zig")` or `(ns proj.mod (:require [proj.other :as o]))`. Dotted symbols are `E101` outside `ns`.
- **Sugar:** multi-arg `+ - * and or`, `(cond ... :let [x e] :some [x e] v :else d)`, `(guard! [test else ...] body...)`, `(for-range [i lo hi] {:max M} body...)`.

## 3. Contracts & Z3 (`malm verify`)

- Function metadata flags: `^:total` (no traps), `^:opaque` (Z3 uses only `:ensures` at call sites), `^:alloc`.
- Function contract map right after params:
  ```clojure
  (defn ^:total ^(! void Err) push [^(&mut S) s ^u32 v]
    {:requires [(< v 100u32)]
     :ensures {:step (match %
                       :ok (= (. s :len) (+ (. (old s) :len) 1usize))
                       [:err _] (= (. s :len) (. (old s) :len)))}}
    ...)
  ```
  `%` is the return value; `(old x)` is `x`'s entry value.
- Struct `:invariant` holds at boundaries (struct construction, calls while `let-mut`/`&mut` is in scope, and function return), NOT after each intermediate `set!`.
- Loops need `{:max M :invariant [...] :variant expr}` for Z3 (unrolled to `:max` or 40 steps; unbounded loops return `UNKNOWN`, never `PROVED`).
- Z3 skips generics and `try!` (reported as `SKIPPED`, not `PROVED`). Use `--expect-manifest` to ratchet proofs without regressions.

## 4. State Machines & Quint (`defmachine` + `malm quint`)

Required map keys (`E220` if missing):
- `:state` — a `defstruct` name
- `:init` — 0-arg fn returning `:state`
- `:invariant` — fn (or vector of fns) taking `:state` and returning `bool`
- `:actions` — map of `:action-key fn-name`
- `:domains` — optional map of `:action-key [[v1 v2 ...] ...]` (one value vector per extra action arg)

```clojure
(defmachine LifecycleMachine
  {:state World
   :init world-init
   :invariant [world-inv]
   :actions {:connect w-connect :lost w-lost :seat w-seat}
   :domains {:connect [[true false]] :seat [[0 1 2 3]]}})
```

`malm quint FILE` runs all three checks automatically: Quint simulation, inductive SMT (`init => inv` and `inv & action => inv'`), and stateful PBT. Note: Quint does not export mutation (`let-mut`/`&mut`), enums, optionals, slices, unions, or error unions — keep Quint-checked machine actions pure value transforms on structs/ints/bools.

## 5. Frequent Error Codes

| Code | Meaning / Fix |
|---|---|
| `E101` | Dotted identifier (`a.b`) outside `ns` — use `(. a :b)` |
| `E201` | Literal overflows target type — add suffix (`0usize`, `1i64`) or widen |
| `E203` | Type mismatch or disagreeing `if`/`match` branches — align types or `(as T x)` |
| `E218` | `^T` tag on expression — only allowed on `defn`/param/`let`/`loop` names |
| `E223`–`E225` | `set!` on non-`let-mut`, write inside `:bound`/`:invariant`, or `&mut` aliasing |
| `E227` | Slice escaping into return, struct field, array, or union |
| `E230` | `alloc`/`free!` or `^:alloc` call from a non-`^:alloc` fn |
| `E233` | Ignored error or error-union statement — `try!` or `match` it |
| `E234` | Mutating array root while an `aget-ref` borrow is in scope |
