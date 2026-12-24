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
    bin/malm expand examples/tour.malm         # the core forms after macros and sugar
    bin/malm map examples/tour.malm            # EDN ledger: types, fns, effects, calls
    bin/malm check examples/tour.malm --edn    # any command: one EDN map on stdout
    ./check.sh                                 # every gate (~1 min)
    MALM_PROPS=full PROPS_SCALE=20 snabb test  # the soak (MALM_ZIG set; ~15 min)
    MALM_PROP_SEED=<seed> snabb test           # replay a failure

A test run writes only under its own directory (test/malm/scratch.clj), so
several can run at once.

For agents (T519): --edn after FILE makes any command print one EDN map
({:file f ...} with :ok, :value or :trap, :results, :machines, :out, :zig)
in place of text, exit codes unchanged. A compile error is {:code :E203
:message :file :line :col :span :fn :from}, and check reports one per broken
defn, all of them in one run (text: one line each). malm map FILE
[--with-verify] prints the ledger: :uses :consts :structs (fields, invariant
count, methods) :arrays :enums :unions :fns (params with :value, :ref or
:mut-ref, ret, :effects #{:mut-params :alloc}, :calls, contract counts, and
with --with-verify the Z3 :verify status) :generics :machines.

Without Zig on PATH, check.sh gets Zig 0.17.1 from ../snabb/zig.scm through
guix shell. For build, set MALM_ZIG to the path that check.sh prints.

## The subset

Types: i8 i16 i32 i64 u8 u16 u32 u64 usize bool f32 f64, defstruct, defarray,
defenum, defunion, deferror, (? T), (slice T) and (! T E). Forms: defn (typed), defmacro,
let, if, do, loop/recur, block/break, + - * (trapping), +% -% *% (wrapping),
quot rem, bit-and bit-or bit-xor, < <= > >= = not=, and or not, (as T x)
(checked conversion), (trunc T x) (keep the low bits), and calls.
recur may only stand in tail position. break may also stand inside an
expression, as a branch: (+ 1 (if full (break :b 0) n)) leaves the
expression and its block at once, as Zig's labelled break does; a bare
break where a value is wanted is E205, and a loop's :bound cannot break
(E214). There is no dot-chain sugar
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
Quint does not encode mutation yet. Z3 (malm verify, T510) does: a let-mut
variable is a cell whose values merge where paths join, a &mut parameter is
the caller's cell. An (uninit A) element is any value there, and the read
before a write that the interpreter traps as :uninit is not encoded.

(for-range [i start end] {:max M} body...) runs body with i from start up to
end (evaluated once; empty when end <= start) as a plain counted while, no
per-iteration bound; :max M claims end - start <= M, checked once (:bound).
M is an integer or a defconst name, so a module built at two sizes unrolls
each loop to its own limit. Z3 unrolls it to its :max (or its literal bounds), each iteration on its
condition; one with neither is skipped.

(let [r (aget-ref a i)] body...) binds r to an element of the array a (a
local or a field path of one, such as (. router :routes)) in place: a
*const pointer in Zig, so reading (. r :field) of an 80-byte struct copies
nothing. The index is checked like aget's. While r is in scope the array's
root may not be written, by set! or by passing it as &mut (E234); aget-ref
only binds a let name.

A defstruct :invariant holds where a value changes hands, not after each
set! (T519): when a struct is built, when a call gets an argument while a
let-mut variable or &mut parameter is in scope, and when a function returns,
on its &mut parameters (on every path, as a Zig defer) and on its value when
the body could take it from one. Each check covers every struct the value
holds (fields, elements, payloads). In between, a struct may break it, so a
two-field update such as (= (bit-and consumed forwarded) 0) needs no order.
Z3 assumes it of every parameter and proves it at each of those points.

Sugar (T519), rewritten to core forms before the checker (a defmacro of
the same name wins): + - * and and or take any number of operands, + - *
left to right, each step checked at its type; (cond test v ... :else d)
with :let [x e] clauses that bind for the clauses after them and :some
[x e] v clauses that are if-some (E112 without a last :else, as if has two
branches); (guard! [test else ... :some [x e] else :let [x e]] body...)
gives the first failing clause's else value or the body, flat instead of
nested ifs. A defmacro body may syntax-quote: `(f ~x ~@xs) builds the list,
name# is a fresh symbol each expansion, and a tag such as ^i32 ~name stays
on the value.

Generics and allocation (T511): (defgeneric G [T ^usize n] {:requires
[...]} (defstruct G [...]) defn ...) lowers to a Zig function
`fn G(comptime T: type, comptime n: usize) type` returning G's struct, with
its defns as declarations (pub in a module). An untagged parameter is a
type, a tagged one an integer Zig knows at compile time. (G u32 4) names an
instance anywhere a type goes; inside G, G alone is its own instance.
Outside, (G/f args) calls defn f (not a defn-); G's parameters come from the
expected type and the arguments (E241 when they cannot). An instance that
breaks :requires is E231. A type parameter's values can be moved, stored and
returned, never compared. (buf T) is heap memory the program owns, Zig's
[]T: a reference, so copies share elements. (len b), (aget b i),
(set! (aget place i) v), (empty-buf T); (alloc T n) gives a (? (buf T)),
nil when out of memory, and (free! b) gives it back. Only an ^:alloc defn
may alloc, free! or call another ^:alloc defn (E230); it takes the caller's
std.mem.Allocator last, and a program's ^:alloc main gets the page
allocator. Using a buf after free! is undefined behaviour, which the
interpreter traps as :freed. Z3 and Quint skip generics.

Modules require each other by name (M2, T519): a file starting
(ns segel.input.router (:require [segel.limits :as lim])) uses lim/MAX,
lim/Box and lim's public defns as lim/right. A name's first segment is the
project and the rest a path, so the file's own name places the root
(segel.input.router in src/input means src) and segel.limits is
src/limits.malm; -I DIR adds roots (DIR/limits.malm, then
DIR/segel/limits.malm). The Zig module imports ../limits_malm.zig, the path
from its own directory, so the code importing both must be rooted above
them, as segel's src/main.zig is (malm build of such a program is not). A
dotted name is E101 anywhere but an ns form. The older (use "limits.malm"
:as lim) still works.

Modules share one runtime with --rt / --shared-rt (T519, T708): lib/malm_rt.zig
is the canonical shared runtime (regenerated by malm emit-rt -o lib/malm_rt.zig),
and malm emit-module FILE --rt malm_rt.zig (or --shared-rt malm_rt for a named
Zig build module) makes the module import it instead of carrying its own ~140-line
copy. Without --rt / --shared-rt a module stays standalone.
emit and emit-module take --fmt to lay the Zig out with zig fmt, one
statement per line (E400 without zig); build always writes its .zig so.

Modules (M2, T503): malm emit-module FILE -o OUT.zig writes a Zig module with
no main: its structs are pub under their own names, with :defaults (what Zig's
.{} leaves out) and :methods (Zig methods), and (T505) each defn is pub under
its Zig name (dashes become underscores) while defn- stays private.

Enums, optionals, slices (M3, T505). (defenum Name [:a :b]) is a Zig enum; a
variant :a is a value of the enum expected where it stands (E202 without one,
E228 for no such variant), and (match e :a x :b y) takes every variant once
(E229), in tail position too. ^(? T) is an optional: nil, (some v),
(or-else e fallback) (fallback evaluated only when e is nil) and
(if-some [x e] then else); no optional holds another. ^(slice T) is a read-only
view: (subslice s lo hi) of a slice or of an array parameter (not a local: a
parameter outlives every slice of it and is never written), (len s) a usize,
(aget s i); lo <= hi <= len and i < len are checked in safe builds (:bounds).
A slice is no return value, field, element or payload (E227), so none
dangles. usize is a 64-bit unsigned integer (suffix 1usize).
(defconst ^T NAME literal) names a value, inlined where used and pub in a
module. Z3 encodes enums (a byte index), optionals (a flag and a payload) and
slices (a length and elements: a slice parameter has at most :slice-max
elements, default 8, and a proof over one says so); Quint exports none of
the three.

Z3 (T510) encodes f32 and f64 in QF_FP (IEEE, ties to even; as to an integer
traps :cast on NaN, an infinity or a value out of range). A loop without :max
is unrolled twice, then :unroll times (default 40); when one may run longer
the verdict is UNKNOWN, never PROVED. Literals are folded and int ranges
tracked, so a 32-bit value widened to i64 gets no overflow check it cannot
fail. test/malm/verify_diff_test.clj holds the verdicts to the interpreter.

Proof gates (T708). Each Z3 query gets a step budget, its rlimit (--rlimit N,
else MALM_Z3_RLIMIT, else 40M, about 20 s on an M1), so a verdict is the same
on a loaded machine; a 300 s wall clock only guards against hangs. A gated core
runs malm verify FILE --fail-on-unknown, which exits 1 unless every function is
PROVED, or ratchets: --manifest-out m.edn records each verdict and contract,
and --expect-manifest m.edn exits 1 when a verdict got weaker, an :ensures or
:invariant clause was lost or changed, or a :requires was added. malm quint works in a
fresh temp directory per run, and a form Quint or Z3 does not lower is
reported (stage export, smt-inductive: reason), not thrown.

Unions and errors (M3, T513). (defenum Name u8 [:a :b]) gives an enum an
integer backing type (Zig enum(u8); E201 when the variants do not fit).
(defunion Name [:a] [:b T] ...) is a Zig union(enum): a variant has no payload
or one of type T (no slice, E227). Where a union is expected, :a is a variant
without a payload and [:b v] one with (E232 when the payload is missing or
extra). match takes [:b x] to bind b's payload or :b to ignore it.
(deferror Name [:A :B]) is a Zig error set, an enum to Malm (variants, match,
=). ^(! T E) is an error union of T (or void) and the deferror E: (ok v), or
(ok) for void, and (err :A) build it where it is expected; (match r [:ok x] a
[:err e] b) takes it apart; (try! r) is r's value or returns r's error from
the function, which must return (! _ E) for the same E (E203), skipping its
:ensures as Zig's try does. An error union or error is never dropped as a
statement (E233) nor compared with = (E203). A struct :defaults also takes
(array-repeat A d) and (S d ...) of constants. Z3 encodes a union as its tag
and one payload per variant, an error union as a flag, a value and an error
index; try! is not encoded yet (skipped), and Quint exports none of them.

## The builder's site

site/index.html is guix-builder's live status page, served by the builder
itself at https://guix-builder.tailbf68ad.ts.net:10000 (tailnet only). Every
10 s it fetches the builder's facts (status.json: daemon and publish
processes, running builds and offload sessions, load, store space, the last
prebuild, the Zig projects in live-checkouts.lock and their newest build
logs) and site/builder.malm, compiled by malm and Zig to wasm32 and inlined as
base64, judges them: ok, busy, needs a look, or down, and each project built,
building, failed or not built here. The server is ~/guix's
desktop/build/builder-site/status.bb (the builder-site service in
modules/engstrand/system/builder-site.scm), which vendors this page. Rebuild
it there:

    MALM_ZIG=... snabb site/build.clj -o ~/guix/desktop/build/builder-site/index.html

test/malm/site_test.clj (in snabb test) builds it and reads it through node
with fixture statuses, one per verdict.

## Layout

    src/malm/read.clj     reader: nodes with spans, numeric suffixes
    src/malm/expand.clj   defmacro: Clojure on data, provenance on the result
    src/malm/check.clj    bidirectional type check to a typed tree
    src/malm/emit.clj     typed tree to Zig
    src/malm/interp.clj   reference semantics, the oracle of the tests
    test/                 property tests (snabb test.check) and examples
    bench/                Malm kernels next to hand-written Zig; snabb bench
