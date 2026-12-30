//! Native Apple M1 Air benchmark & differential check for Z3-verified `grove_core_malm.zig`.
//! Compiles with Zig 0.17.1 (`-O ReleaseFast`) and imports the exact Z3-verified Malm core.
const std = @import("std");
const linux = std.os.linux;
const core = @import("grove_core_malm.zig");

fn writeStdout(msg: []const u8) void {
    var off: usize = 0;
    while (off < msg.len) {
        const rc = linux.write(1, msg.ptr + off, msg.len - off);
        if (@as(isize, @bitCast(rc)) <= 0) break;
        off += rc;
    }
}

fn printFmt(comptime fmt: []const u8, args: anytype) void {
    var buf: [512]u8 = undefined;
    const s = std.fmt.bufPrint(&buf, fmt, args) catch return;
    writeStdout(s);
}

fn nowNs() u64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * 1_000_000_000 + @as(u64, @intCast(ts.nsec));
}

fn edgeDescLess(_: void, a: core.EdgeKey, b: core.EdgeKey) bool {
    return core.edge_key_gt(a, b);
}

fn ufFind(uf: []u32, x0: u32) u32 {
    var x = x0;
    while (uf[x] != x) {
        uf[x] = uf[uf[x]];
        x = uf[x];
    }
    return x;
}

const ProjStats = struct {
    primary: u32 = 0,
    ref_conflicts: u32 = 0,
    cycle_conflicts: u32 = 0,
    slot_conflicts: u32 = 0,
};

fn projectNative(
    edges: []core.EdgeKey,
    n_nodes: u32,
    parent_of: []u32,
    uf: []u32,
    slot_used: []u64,
    verify_against_malm_guard: bool,
) ProjStats {
    std.mem.sort(core.EdgeKey, edges, {}, edgeDescLess);
    @memset(parent_of[0..n_nodes], core.NO_PARENT);
    for (0..n_nodes) |i| uf[i] = @intCast(i);
    @memset(slot_used, 0);

    var malm_parents: core.ParentTable = @splat(core.NO_PARENT);
    var st = ProjStats{};

    for (edges) |e| {
        const target_is_root = (e.child == 0);
        const has_primary = (!target_is_root and parent_of[e.child] != core.NO_PARENT);
        var creates_cycle = false;
        if (!target_is_root and !has_primary) {
            const rp = ufFind(uf, e.parent);
            const rc = ufFind(uf, e.child);
            creates_cycle = (rp == rc);
            if (verify_against_malm_guard and n_nodes <= core.MAX_NODES) {
                const malm_cyc = core.would_create_cycle(&malm_parents, n_nodes, e.parent, e.child);
                if (malm_cyc != creates_cycle) {
                    @panic("DSU cycle guard disagreed with Z3-verified Malm would_create_cycle!");
                }
            }
        }
        // Simple open-addressed slot tag check for benchmark fidelity
        const slot_key: u64 = (@as(u64, e.parent) << 16) | @as(u64, e.pos);
        const h = @as(usize, @intCast((slot_key *% 0x9e3779b97f4a7c15) >> 48)) & (slot_used.len - 1);
        const slot_occ = (slot_used[h] == slot_key and slot_key != 0);

        const cls = core.classify_edge(false, target_is_root, has_primary, creates_cycle, slot_occ);
        switch (cls) {
            core.EDGE_PRIMARY => {
                parent_of[e.child] = e.parent;
                uf[ufFind(uf, e.child)] = ufFind(uf, e.parent);
                if (verify_against_malm_guard and n_nodes <= core.MAX_NODES) {
                    malm_parents[e.child] = e.parent;
                }
                if (slot_key != 0) slot_used[h] = slot_key;
                st.primary += 1;
            },
            core.EDGE_SLOT_CONFLICT => {
                parent_of[e.child] = e.parent;
                uf[ufFind(uf, e.child)] = ufFind(uf, e.parent);
                if (verify_against_malm_guard and n_nodes <= core.MAX_NODES) {
                    malm_parents[e.child] = e.parent;
                }
                st.primary += 1;
                st.slot_conflicts += 1;
            },
            core.EDGE_REF_CONFLICT => st.ref_conflicts += 1,
            core.EDGE_CYCLE_CONFLICT => st.cycle_conflicts += 1,
            else => {},
        }
    }
    return st;
}

pub fn main() !void {
    const alloc = std.heap.page_allocator;
    writeStdout("========================================================================\n");
    writeStdout("RUNA Native Zig Benchmark (Importing Z3-Verified grove_core_malm.zig)\n");
    writeStdout("========================================================================\n");

    // 1. Differential Check: DSU vs Z3-verified Malm `would_create_cycle` on 64-node adversarial graph
    {
        const n: u32 = 64;
        var edges_buf: [128]core.EdgeKey = undefined;
        var m: usize = 0;
        // Base tree 0 -> 1..63
        for (1..n) |i| {
            edges_buf[m] = .{ .clock = @intCast(i), .replica = 0, .parent = @intCast(i / 4), .pos = @intCast(i % 4), .child = @intCast(i) };
            m += 1;
        }
        // Inject 2-agent mutual move (10 <-> 11) and 3-agent cycle (20 -> 21 -> 22 -> 20) + ref conflicts
        edges_buf[m] = .{ .clock = 500, .replica = 2, .parent = 11, .pos = 0, .child = 10 };
        m += 1;
        edges_buf[m] = .{ .clock = 500, .replica = 1, .parent = 10, .pos = 0, .child = 11 };
        m += 1;
        edges_buf[m] = .{ .clock = 600, .replica = 3, .parent = 22, .pos = 0, .child = 20 };
        m += 1;
        edges_buf[m] = .{ .clock = 600, .replica = 2, .parent = 21, .pos = 0, .child = 22 };
        m += 1;
        edges_buf[m] = .{ .clock = 600, .replica = 1, .parent = 20, .pos = 0, .child = 21 };
        m += 1;
        // Multi-parent ref conflict on node 30
        edges_buf[m] = .{ .clock = 700, .replica = 1, .parent = 2, .pos = 1, .child = 30 };
        m += 1;
        edges_buf[m] = .{ .clock = 700, .replica = 2, .parent = 3, .pos = 1, .child = 30 };
        m += 1;

        var parent_of: [64]u32 = undefined;
        var uf: [64]u32 = undefined;
        var slot_used: [256]u64 = undefined;
        const st = projectNative(edges_buf[0..m], n, &parent_of, &uf, &slot_used, true);
        printFmt("[DiffCheck 64-node adversarial] primary={d} ref_conflicts={d} cycle_conflicts={d} slot_conflicts={d} (DSU == Z3-Malm 100%)\n", .{
            st.primary, st.ref_conflicts, st.cycle_conflicts, st.slot_conflicts,
        });
        if (st.cycle_conflicts < 2) @panic("Expected >= 2 cycle conflicts (2-cycle + 3-cycle)!");
    }

    // 2. Scaling benchmarks: 100 / 1,000 / 5,000 / 20,000 AST nodes
    const sizes = [_]u32{ 100, 1000, 5000, 20000 };
    const trials: usize = 51;

    for (sizes) |n_nodes| {
        const extra_ops: usize = 60;
        const n_edges: usize = (n_nodes - 1) + extra_ops;
        const orig_edges = try alloc.alloc(core.EdgeKey, n_edges);
        defer alloc.free(orig_edges);
        const work_edges = try alloc.alloc(core.EdgeKey, n_edges);
        defer alloc.free(work_edges);
        const parent_of = try alloc.alloc(u32, n_nodes);
        defer alloc.free(parent_of);
        const uf = try alloc.alloc(u32, n_nodes);
        defer alloc.free(uf);
        const slot_used = try alloc.alloc(u64, 65536);
        defer alloc.free(slot_used);

        // Build deterministic realistic AST tree + 60 concurrent ops (moves, mutual moves, slot conflicts)
        var x: u64 = 0x123456789abcdef;
        for (1..n_nodes) |i| {
            orig_edges[i - 1] = .{
                .clock = @intCast(i),
                .replica = 0,
                .parent = @intCast((i - 1) / 4),
                .pos = @intCast((i - 1) % 4),
                .child = @intCast(i),
            };
        }
        for (0..extra_ops) |k| {
            x ^= x << 13;
            x ^= x >> 7;
            x ^= x << 17;
            const p: u32 = @intCast(1 + (x % (n_nodes - 1)));
            const c: u32 = @intCast(1 + ((x >> 16) % (n_nodes - 1)));
            orig_edges[(n_nodes - 1) + k] = .{
                .clock = @intCast(n_nodes + 100 + k),
                .replica = @intCast(1 + (k % 4)),
                .parent = p,
                .pos = @intCast(k % 4),
                .child = c,
            };
        }

        // Warmup 5 runs
        for (0..5) |_| {
            @memcpy(work_edges, orig_edges);
            const s = projectNative(work_edges, n_nodes, parent_of, uf, slot_used, false);
            std.mem.doNotOptimizeAway(s);
        }

        var durs: [trials]u64 = undefined;
        var last_st = ProjStats{};
        for (0..trials) |t| {
            @memcpy(work_edges, orig_edges);
            const t0 = nowNs();
            last_st = projectNative(work_edges, n_nodes, parent_of, uf, slot_used, false);
            const t1 = nowNs();
            std.mem.doNotOptimizeAway(last_st);
            durs[t] = t1 - t0;
        }
        std.mem.sort(u64, &durs, {}, std.sort.asc(u64));
        const med_us = @as(f64, @floatFromInt(durs[trials / 2])) / 1000.0;
        const p95_us = @as(f64, @floatFromInt(durs[(trials * 95) / 100])) / 1000.0;
        printFmt("[Native Zig M1] nodes={d:5} edges={d:5} | merge+proj med={d:7.2} us ({d:5.3} ms) | p95={d:7.2} us ({d:5.3} ms) | primary={d} ref={d} cyc={d}\n", .{
            n_nodes, n_edges, med_us, med_us / 1000.0, p95_us, p95_us / 1000.0,
            last_st.primary, last_st.ref_conflicts, last_st.cycle_conflicts,
        });
    }
}
