const std = @import("std");
const bench = @import("bench");
const testing = std.testing;

test "median and mad" {
    const a = testing.allocator;
    var arena = std.heap.ArenaAllocator.init(a);
    defer arena.deinit();
    const xs = [_]f64{ 5, 1, 3, 2, 4 };
    try testing.expectEqual(3, bench.median(arena.allocator(), &xs));
    try testing.expectEqual(1, bench.mad(arena.allocator(), &xs));
    try testing.expectEqual(2.5, bench.median(arena.allocator(), &[_]f64{ 1, 2, 3, 4 }));
}

test "Mann-Whitney tells shifted samples apart and not same ones" {
    const xs = [_]f64{ 10, 11, 10.5, 10.2, 10.8, 10.1, 10.9, 10.4, 10.6, 10.3 };
    var ys: [10]f64 = undefined;
    for (&ys, xs) |*y, x| y.* = x + 2;
    try testing.expect(bench.mannWhitneyP(&xs, &ys) < 0.001);
    try testing.expect(bench.mannWhitneyP(&xs, &xs) > 0.9);
    try testing.expectEqual(1, bench.mannWhitneyP(xs[0..2], ys[0..2]));
}

fn result(median: f64, insn: ?f64, allocs: ?f64, samples: []const f64) bench.Result {
    return .{ .name = "x", .median = median, .samples = samples, .instructions = insn, .instructions_mad = 0, .allocs = allocs };
}

fn withCycles(r: bench.Result, cycles: []const f64) bench.Result {
    var x = r;
    x.cycle_samples = cycles;
    x.cycles = cycles[cycles.len / 2];
    return x;
}

const base_t = [_]f64{ 100, 101, 99, 100, 102, 98, 100, 101, 99, 100, 100 };
const slow_t = [_]f64{ 130, 131, 129, 130, 132, 128, 130, 131, 129, 130, 130 };
const tad_t = [_]f64{ 110, 111, 109, 110, 112, 108, 110, 111, 109, 110, 110 };

test "the gate: more instructions fail, the same pass" {
    const base = result(100, 1000, 0, &base_t);
    try testing.expectEqual(.ok, bench.compare(result(100, 1010, 0, &base_t), base, .fast, true, .{}).verdict);
    try testing.expectEqual(.regression, bench.compare(result(100, 1100, 0, &base_t), base, .fast, true, .{}).verdict);
}

test "the gate: any more allocations per op fail" {
    const base = result(100, 1000, 0, &base_t);
    try testing.expectEqual(.regression, bench.compare(result(100, 1000, 1, &base_t), base, .fast, true, .{}).verdict);
    const amortized = result(100, 1000, 0.5, &base_t);
    try testing.expectEqual(.ok, bench.compare(result(100, 1000, 0.502, &base_t), amortized, .fast, true, .{}).verdict);
}

test "the gate: time warns in a fast run with counters, fails in a long one" {
    const base = result(100, 1000, 0, &base_t);
    try testing.expectEqual(.slower, bench.compare(result(130, 1000, 0, &slow_t), base, .fast, true, .{}).verdict);
    try testing.expectEqual(.regression, bench.compare(result(130, 1000, 0, &slow_t), base, .long, true, .{}).verdict);
    try testing.expectEqual(.ok, bench.compare(result(110, 1000, 0, &tad_t), base, .fast, true, .{}).verdict);
    try testing.expectEqual(.regression, bench.compare(result(110, 1000, 0, &tad_t), base, .long, true, .{}).verdict);
    try testing.expectEqual(.regression, bench.compare(result(130, null, 0, &slow_t), result(100, null, 0, &base_t), .fast, true, .{}).verdict);
    try testing.expectEqual(.ok, bench.compare(result(130, 1000, 0, &slow_t), base, .long, false, .{}).verdict);
    try testing.expectEqual(.faster, bench.compare(result(100, 1000, 0, &base_t), result(130, 1000, 0, &slow_t), .long, true, .{}).verdict);
}

test "the gate: with cycles, a slower clock is not a regression and more cycles are" {
    const base = withCycles(result(100, 1000, 0, &base_t), &base_t);
    try testing.expectEqual(.ok, bench.compare(withCycles(result(130, 1000, 0, &slow_t), &base_t), base, .long, true, .{}).verdict);
    try testing.expectEqual(.regression, bench.compare(withCycles(result(100, 1000, 0, &base_t), &slow_t), base, .long, true, .{}).verdict);
    try testing.expectEqual(.slower, bench.compare(withCycles(result(100, 1000, 0, &base_t), &slow_t), base, .fast, true, .{}).verdict);
}

test "the gate: a metric past its tolerance fails; a new case is new" {
    const m = bench.Result{ .name = "size/x", .kind = .metric, .median = 1000, .tolerance = 0.02 };
    var bigger = m;
    bigger.median = 1030;
    var same = m;
    same.median = 1015;
    try testing.expectEqual(.regression, bench.compare(bigger, m, .fast, true, .{}).verdict);
    try testing.expectEqual(.ok, bench.compare(same, m, .fast, true, .{}).verdict);
    try testing.expectEqual(.new, bench.compare(m, null, .fast, true, .{}).verdict);
}

test "a report survives JSON" {
    var arena = std.heap.ArenaAllocator.init(testing.allocator);
    defer arena.deinit();
    const a = arena.allocator();
    var res = result(1, 2, 0, &base_t);
    res.max_instructions = 500;
    const r: bench.Report = .{ .project = "p", .mode = .long, .host = "h", .cpu = 7, .pmu = "apple_firestorm_pmu", .counters = true, .results = &.{res} };
    const text = try std.json.Stringify.valueAlloc(a, r, .{});
    const back = bench.parseReport(a, text).?;
    try testing.expectEqualStrings("p", back.project);
    try testing.expectEqual(.long, back.mode);
    try testing.expectEqual(7, back.cpu.?);
    try testing.expectEqual(2, back.results[0].instructions.?);
    try testing.expectEqual(500, back.results[0].max_instructions.?);
    try testing.expectEqual(base_t.len, back.results[0].samples.len);
    try testing.expect(bench.parseReport(a, "{\"schema\":\"other\"}") == null);
}

test "the gate: hard instruction and allocation budgets fail with or without baseline" {
    const base = result(100, 1000, 0, &base_t);
    var within = result(100, 950, 0, &base_t);
    within.max_instructions = 1000;
    within.max_allocs = 0;
    try testing.expectEqual(.ok, bench.compare(within, base, .fast, true, .{}).verdict);
    try testing.expectEqual(.new, bench.compare(within, null, .fast, true, .{}).verdict);

    var over_insn = result(100, 1001, 0, &base_t);
    over_insn.max_instructions = 1000;
    const c_with_base = bench.compare(over_insn, base, .fast, true, .{});
    try testing.expectEqual(.regression, c_with_base.verdict);
    try testing.expect(std.mem.indexOf(u8, c_with_base.reason(), "over budget") != null);

    const c_no_base = bench.compare(over_insn, null, .fast, true, .{});
    try testing.expectEqual(.regression, c_no_base.verdict);
    try testing.expect(std.mem.indexOf(u8, c_no_base.reason(), "over budget") != null);

    var over_alloc = result(100, 900, 1, &base_t);
    over_alloc.max_allocs = 0;
    try testing.expectEqual(.regression, bench.compare(over_alloc, null, .fast, true, .{}).verdict);
}

test "malm-facts/1 JSON parsing and schema check" {
    var arena = std.heap.ArenaAllocator.init(testing.allocator);
    defer arena.deinit();
    const a = arena.allocator();
    const sample =
        \\{
        \\  "schema": "malm-facts/1",
        \\  "file": "bench/clip.malm",
        \\  "mode": "fast",
        \\  "codegen": true,
        \\  "functions": [
        \\    {
        \\      "name": "boxes-subtract!",
        \\      "pub": false,
        \\      "ir_before": 180,
        \\      "ir_after": 92,
        \\      "code_bytes": 480,
        \\      "inlined": [{"callee": "box-empty", "count": 9, "cost": -25, "threshold": 337}],
        \\      "not_inlined": [],
        \\      "loops": [{"status": "not_vectorized", "reason": "loop not vectorized: cannot identify array bounds"}]
        \\    },
        \\    {
        \\      "name": "main",
        \\      "pub": false,
        \\      "ir_before": 90,
        \\      "ir_after": 60,
        \\      "code_bytes": 724,
        \\      "inlined": [{"callee": "boxes-area", "count": 1, "cost": 80, "threshold": 225}],
        \\      "not_inlined": [{"callee": "boxes-subtract!", "count": 5, "cost": 440, "threshold": 225, "callee_ir": 180, "reason": "too costly to inline (cost=440 > threshold=225, callee=180 IR instructions)"}],
        \\      "loops": [{"status": "vectorized", "width": 2, "interleave": 2, "reason": "vectorized loop"}]
        \\    }
        \\  ]
        \\}
    ;
    const cf = bench.parseCompilerFacts(a, sample).?;
    try testing.expectEqualStrings("bench/clip.malm", cf.file);
    try testing.expectEqualStrings("fast", cf.mode);
    try testing.expect(cf.codegen);
    try testing.expectEqual(@as(usize, 2), cf.functions.len);
    try testing.expectEqual(@as(u64, 480), cf.functions[0].code_bytes.?);
    try testing.expectEqual(@as(u64, 92), cf.functions[0].ir_after.?);
    try testing.expectEqualStrings("not_vectorized", cf.functions[0].loops[0].status);
    try testing.expectEqual(@as(u64, 180), cf.functions[1].not_inlined[0].callee_ir.?);
    try testing.expect(bench.parseCompilerFacts(a, "{\"schema\":\"other\"}") == null);
    try testing.expect(bench.parseCompilerFacts(a, "not json") == null);
}
