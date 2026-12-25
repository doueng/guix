const std = @import("std");
const snabb = @import("snabb");
const bench = @import("bench");
const api = snabb.api;
const Value = api.value.Value;

pub const snabb_count_allocs = true;

var process_init: std.process.Init = undefined;

pub fn main(init: std.process.Init) !void {
    process_init = init;
    snabb.embed = .{ .init = noInit, .main = run };
    const dumping = init.minimal.args.vector.len > 1 and std.mem.eql(u8, std.mem.span(init.minimal.args.vector[1]), "--dump-image");
    if (!dumping and init.environ_map.get("FBB_IMAGE") == null and init.environ_map.get("FBB_NO_IMAGE") == null) return bootFromImage(init);
    return snabb.main(init.minimal);
}

fn bootFromImage(init: std.process.Init) !void {
    const a = init.arena.allocator();
    const argv = try init.minimal.args.toSlice(a);
    const path = try std.fmt.allocPrint(a, "/tmp/snabb-bench-{d}.img", .{std.os.linux.getpid()});
    const self: std.process.ReplaceOptions.Exe = .{ .explicit = .{ .dir = std.Io.Dir.cwd(), .path = "/proc/self/exe" } };
    const dump = try std.process.run(init.gpa, init.io, .{ .exe = self, .argv = &.{ argv[0], "--dump-image", path } });
    if (dump.term != .exited or dump.term.exited != 0) {
        std.debug.print("bench: --dump-image failed: {s}\n", .{dump.stderr});
        return error.DumpImage;
    }
    try init.environ_map.put("FBB_IMAGE", path);
    return std.process.replace(init.io, .{ .exe = self, .argv = argv, .environ_map = init.environ_map });
}

fn noInit() anyerror!void {}

fn heapProbe() bench.Probe {
    return .{ .allocs = api.heap.alloc_count, .bytes = api.heap.alloc_total_bytes };
}

fn load(src: []const u8) !Value {
    return api.rt.loadString(src, .nil);
}

const Call = struct {
    f: Value,
    args: [1]Value = .{.nil},
    n: usize = 0,
    fn op(c: *Call) !void {
        bench.keep(try api.eval.call(c.f, c.args[0..c.n]));
    }
};

const Read = struct {
    src: []const u8,
    fn op(r: *Read) !void {
        var rd = api.reader.Reader{ .src = r.src };
        while (try rd.read()) |v| bench.keep(v);
    }
};

const Print = struct {
    v: Value,
    fn op(p: *Print) !void {
        var b = api.str.Builder{};
        try api.printer.prStr(&b, p.v, true);
        bench.keep(b.len);
    }
};

const Expand = struct {
    form: Value,
    fn op(e: *Expand) !void {
        bench.keep(try api.analyze.macroexpand1(e.form));
    }
};

const Load = struct {
    src: []const u8,
    fn op(l: *Load) !void {
        bench.keep(try load(l.src));
    }
};

const pause_p90_budget_ns: u64 = 1_000_000;
const pause_max_budget_ns: u64 = 4_000_000;

fn framePauses(h: *bench.Harness) !bool {
    if (!h.selected("gc/frame-pause")) return false;
    const frame = try load("(fn [] (loop [i 0 acc 0] (if (< i 2000) (recur (inc i) (+ acc (count (assoc {:a i} :b (str i))))) acc)))");
    api.gc.collectMajor();
    api.gc.resetPauses();
    const ns0 = api.gc.collect_ns;
    const t0 = monotonicNs();
    for (0..frames) |_| bench.keep(try api.eval.call(frame, &.{}));
    const loop_ns = monotonicNs() - t0;
    const p = api.gc.pauses();
    const c = api.gc.cpuPauses();
    const gc_ns = api.gc.collect_ns - ns0;
    try h.metric("gc/frame-pause-p50", @floatFromInt(p.p50_ns), .{ .unit = "ns", .tolerance = 0.5 });
    try h.metric("gc/frame-pause-p99", @floatFromInt(p.p99_ns), .{ .unit = "ns", .tolerance = 0.5 });
    try h.metric("gc/frame-pause-max", @floatFromInt(p.max_ns), .{ .unit = "ns", .tolerance = 1.0 });
    try h.metric("gc/frame-pause-cpu-p90", @floatFromInt(c.p90_ns), .{ .unit = "ns", .tolerance = 0.5 });
    try h.metric("gc/frame-pause-cpu-p99", @floatFromInt(c.p99_ns), .{ .unit = "ns", .tolerance = 0.5 });
    try h.metric("gc/frame-pause-cpu-max", @floatFromInt(c.max_ns), .{ .unit = "ns", .tolerance = 1.0 });
    try h.metric("gc/frame-collections", @floatFromInt(p.n), .{ .unit = "count", .tolerance = 0.5 });
    try h.metric("gc/frame-gc-percent", 100 * @as(f64, @floatFromInt(gc_ns)) / @as(f64, @floatFromInt(loop_ns)), .{ .unit = "%", .tolerance = 0.5 });
    var in_frame: u32 = 0;
    var between: u32 = 0;
    for (0..frames) |_| {
        const n0 = api.gc.collections;
        bench.keep(try api.eval.call(frame, &.{}));
        in_frame += api.gc.collections - n0;
        if (api.gc.betweenFrames()) between += 1;
    }
    try h.metric("gc/frame-hook-collections-between", @floatFromInt(between), .{ .unit = "count", .tolerance = 0.5 });
    try h.metric("gc/frame-hook-collections-in-frame", @floatFromInt(in_frame), .{ .unit = "count" });
    if (in_frame > 0 or between == 0) std.debug.print("gc/frame-pause: with gc.betweenFrames, {d} collections ran inside a frame and {d} between\n", .{ in_frame, between });
    const over = c.p90_ns > pause_p90_budget_ns or c.max_ns > pause_max_budget_ns or in_frame > 0 or between == 0;
    if (over) std.debug.print("gc/frame-pause: over the pause budget: CPU p90 {d} us (budget {d}), max {d} us (budget {d})\n", .{ c.p90_ns / 1000, pause_p90_budget_ns / 1000, c.max_ns / 1000, pause_max_budget_ns / 1000 });
    return over;
}

const frames = 1500;

fn monotonicNs() u64 {
    var ts: std.os.linux.timespec = undefined;
    _ = std.os.linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * std.time.ns_per_s + @as(u64, @intCast(ts.nsec));
}

const Collect = struct {
    major: bool,
    fn op(c: *Collect) void {
        if (c.major) api.gc.collectMajor() else api.gc.collect();
    }
};

const code_chunk =
    \\(defn parse-entry
    \\  "Splits a log line into a map of its fields."
    \\  [line {:keys [sep keep?] :or {sep \space}}]
    \\  (let [[ts level & more] (clojure.string/split line #" ")
    \\        msg (clojure.string/join " " more)]
    \\    (cond-> {:ts (parse-long ts) :level (keyword level) :msg msg}
    \\      keep? (assoc :raw line)
    \\      (= level "ERROR") (update :alerts (fnil conj []) [:page "on-call" 42 3.5]))))
    \\
;

pub fn run(args: []const [:0]const u8) anyerror!void {
    _ = args;
    if (process_init.environ_map.get("FBB_IMAGE")) |p| if (std.mem.startsWith(u8, p, "/tmp/snabb-bench-")) std.Io.Dir.deleteFileAbsolute(process_init.io, p) catch {};
    var h = try bench.Harness.init(process_init);
    h.probe = heapProbe;
    h.before_sample = api.gc.collectMajor;
    h.isolate = true;
    const gpa = process_init.gpa;
    try h.metric("heap/after-boot", @floatFromInt(api.heap.used()), .{ .unit = "bytes", .tolerance = 0.03 });

    const code = try gpa.alloc(u8, code_chunk.len * 40);
    defer gpa.free(code);
    for (0..40) |i| @memcpy(code[i * code_chunk.len ..][0..code_chunk.len], code_chunk);
    var read_code: Read = .{ .src = code };
    try h.run("read/code-16k", .{ .bytes = code.len }, &read_code, Read.op);
    var edn: std.ArrayList(u8) = .empty;
    defer edn.deinit(gpa);
    try edn.appendSlice(gpa, "[");
    for (0..64) |i| try edn.print(gpa, "{{:id {d} :title \"{s}\"}} ", .{ i, "a fairly long string of words that a note or a log line would hold, with no escapes in it at all" });
    try edn.appendSlice(gpa, "]");
    var read_edn: Read = .{ .src = edn.items };
    try h.run("read/edn-strings", .{ .bytes = edn.items.len }, &read_edn, Read.op);

    var print: Print = .{ .v = try load("(def bench-data (vec (for [i (range 50)] {:id i :name (str \"item-\" i) :tags #{:a :b} :score (* i 1.5)})))") };
    print.v = try load("bench-data");
    try h.run("print/pr-str-50-maps", .{}, &print, Print.op);

    _ = try load("(defn bench-inc [x] (+ x 1))");
    _ = try load("(defn bench-fib [n] (if (< n 2) n (+ (bench-fib (- n 1)) (bench-fib (- n 2)))))");
    var call_inc: Call = .{ .f = try load("bench-inc"), .args = .{Value.makeFix(41)}, .n = 1 };
    try h.run("eval/call-inc", .{ .max_allocs = 0 }, &call_inc, Call.op);
    var fib: Call = .{ .f = try load("(fn [] (bench-fib 15))") };
    try h.run("eval/fib-15", .{ .max_allocs = 0 }, &fib, Call.op);
    var loop: Call = .{ .f = try load("(fn [] (loop [i 0 s 0] (if (< i 1000) (recur (inc i) (+ s i)) s)))") };
    try h.run("eval/loop-sum-1000", .{ .max_allocs = 0 }, &loop, Call.op);

    var expand: Expand = .{ .form = try load("'(defn f [x] (when (pos? x) (-> x inc (* 2))))") };
    try h.run("macroexpand/defn", .{}, &expand, Expand.op);
    var load_fn: Load = .{ .src = "(fn [x] (if (pos? x) (* x 2) (- x)))" };
    try h.run("compile/fn-form", .{}, &load_fn, Load.op);

    var assoc: Call = .{ .f = try load("(fn [] (loop [m {} i 0] (if (< i 100) (recur (assoc m i i) (inc i)) m)))") };
    try h.run("coll/assoc-100", .{}, &assoc, Call.op);
    var conj: Call = .{ .f = try load("(fn [] (loop [v [] i 0] (if (< i 1000) (recur (conj v i) (inc i)) v)))") };
    try h.run("coll/conj-vec-1000", .{}, &conj, Call.op);
    _ = try load("(def bench-map (zipmap (map keyword (map str (range 64))) (range 64)))");
    var get: Call = .{ .f = try load("(fn [] (get bench-map :42))") };
    try h.run("coll/get-kw-map-64", .{ .max_allocs = 0 }, &get, Call.op);
    _ = try load("(def bench-nested {3 {:n 1} 5 {:n 2}})");
    var update_in: Call = .{ .f = try load("(fn [] (update-in bench-nested [3 :n] + 1))") };
    try h.run("coll/update-in-2", .{}, &update_in, Call.op);
    _ = try load("(def bench-text (apply str (repeat 400 \"the quick brown fox jumps over the lazy dog \")))");
    var index_of: Call = .{ .f = try load("(fn [] (clojure.string/index-of bench-text \"needle\"))") };
    try h.run("str/index-of-miss-17k", .{ .max_allocs = 0, .bytes = 400 * 44 }, &index_of, Call.op);
    var count: Call = .{ .f = try load("(fn [] (count bench-text))") };
    try h.run("str/count-17k", .{ .max_allocs = 0, .bytes = 400 * 44 }, &count, Call.op);

    _ = try load("(def bench-live (vec (for [i (range 20000)] {:i i :s (str i)})))");
    var minor: Collect = .{ .major = false };
    try h.run("gc/minor-20k-live", .{}, &minor, Collect.op);
    var major: Collect = .{ .major = true };
    try h.run("gc/major-20k-live", .{}, &major, Collect.op);
    const over_budget = try framePauses(&h);

    const code_ = try h.finish();
    h.deinit();
    std.process.exit(if (over_budget and h.check) 1 else code_);
}
