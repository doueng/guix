# malm

A prototype of Malm, the Clojure-style systems Lisp described in the design
doc (malm-design-doc.md, Draft v0.1). It tests the doc's riskiest claim:
Lisp source with Clojure macros can compile to code that matches Zig.
It does this with the smallest pipeline that can answer the question:

    text -> reader (spans) -> macros (Clojure, run by snabb) -> bidirectional
    type check -> Zig source -> zig build-exe

Zig is the backend. It provides LLVM, the safety modes, C import and a
toolchain this setup already packages, so the prototype needs no IR, LLVM
binding or JIT of its own. docs/report.html has the review, the
measurements and the recommendation.

## Try it

    bin/malm run examples/tour.malm            # interpret: 111076
    MALM_ZIG=$(which zig) bin/malm build examples/tour.malm --mode fast
    ./examples/tour
    bin/malm emit examples/tour.malm           # the Zig it lowers to
    ./check.sh                                 # every gate (~1 min)
    MALM_PROPS=full PROPS_SCALE=20 snabb test  # the soak (MALM_ZIG set; ~15 min)
    MALM_PROP_SEED=<seed> snabb test           # replay a failure

Without Zig on PATH, check.sh gets Zig 0.17.1 from ../snabb/zig.scm through
guix shell. For build, set MALM_ZIG to the path that check.sh prints.

## The subset

Types: i8 i16 i32 i64 u8 u16 u32 u64 bool. Forms: defn (typed), defmacro,
let, if, do, loop/recur, block/break, + - * (trapping), +% -% *% (wrapping),
quot rem, bit-and bit-or bit-xor, < <= > >= = not=, and or not, (as T x)
(checked conversion), (trunc T x) (keep the low bits), and calls.
recur and break may only stand in tail position. There is no dot-chain sugar
(a.b.c is error E101). A literal with no suffix takes the type the checker
expects there, and must fit it. Malm folds no constants, so every trap
happens at run time. rem is exact: (rem MIN -1) is 0, while (quot MIN -1)
traps. A program needs a main that takes no arguments (E304). A type tag ^T
stands only on a defn name, a parameter or a let or loop binding name (E218
elsewhere); to convert, use (as T x).

Local mutation (M1, T503): (let-mut [x init ...] body...) binds variables
that (set! place v) may write; a place is a let-mut name followed by
(. place :field) and (aget place i) steps, and set! has v's value. A
parameter ^(&mut T) p is the caller's let-mut variable itself (a Zig *T): the
caller passes a let-mut name, never twice in one call nor alongside another
argument that reads it (E225). Anything else set! is E223; a write inside a
loop's :bound is E224, as fast builds skip the bound. ^void on a defn name:
it returns nothing (main may not). (uninit A) is an array whose elements are
not set yet, as Zig's undefined: reading one first is undefined behaviour,
which the interpreter traps as :uninit and compiled code does not check.
Z3 (malm verify) and Quint do not encode mutation yet: a function that uses it
is reported skipped, never proved.

## Layout

    src/malm/read.clj     reader: nodes with spans, numeric suffixes
    src/malm/expand.clj   defmacro: Clojure on data, provenance on the result
    src/malm/check.clj    bidirectional type check to a typed tree
    src/malm/emit.clj     typed tree to Zig
    src/malm/interp.clj   reference semantics, the oracle of the tests
    test/                 property tests (snabb test.check) and examples
    bench/                Malm kernels next to hand-written Zig; snabb bench
