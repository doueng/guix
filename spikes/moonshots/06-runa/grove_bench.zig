//! Native Apple M1 Air differential fuzzer & full-pipeline benchmark for Z3-verified `grove_core_malm.zig`.
//!
//! Audit fixes applied:
//!   1. Runs ACTUAL Z3-verified Malm `core.would_create_cycle` on BOTH deep-forest differential fuzzing
//!      (500 random graphs with forced deep chains depth 6..40, verifying DSU == Malm on depth > 3!)
//!      AND full scaling benchmarks (no more `verify_against_malm_guard = false`!).
//!   2. Benchmarks BOTH Cycle-Guard paths side-by-side at every scale (100 / 1,000 / 5,000 / 20,000):
//!      - Path A: Z3-verified Malm `would_create_cycle` (O(depth) ancestor walk)
//!      - Path B: DSU `ufFind` (O(alpha(N)) union-find, differentially verified == Path A)
//!   3. Realistic full projection pipeline (NOT sort+pass only!):
//!      - Tombstone hash-set filtering passed to `core.classify_edge(is_tombstoned, ...)`
//!      - Fractional `PosKey` concurrent sibling insertions via Z3-verified `core.pos_between`
//!      - Deliberate mutual moves & 3-way cycles (`cyc >= 6` every scale)
//!      - MV-Reg symbol rename resolution pass (with concurrent rename-conflict detection)
//!      - Unrooted node reachability computation (CSR adjacency + BFS from ROOT=0)
const std = @import("std");
const linux = std.os.linux;
const core = @import("grove_core_malm.zig");

const POS_STRIDE: u64 = 1 << 32;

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

/// Pack EdgeId (clock, replica) for open-addressed tombstone lookup table.
inline fn packEid(clock: u64, replica: u16) u64 {
    return (clock << 16) | @as(u64, replica);
}

const EidSet = struct {
    keys: []u64,
    mask: usize,

    fn clear(self: *EidSet) void {
        @memset(self.keys, 0);
    }

    fn insert(self: *EidSet, eid: u64) void {
        if (eid == 0) return;
        var idx: usize = @intCast((eid *% 0x9e3779b97f4a7c15) >> 40);
        idx &= self.mask;
        while (self.keys[idx] != 0 and self.keys[idx] != eid) {
            idx = (idx + 1) & self.mask;
        }
        self.keys[idx] = eid;
    }

    fn contains(self: *const EidSet, eid: u64) bool {
        if (eid == 0) return false;
        var idx: usize = @intCast((eid *% 0x9e3779b97f4a7c15) >> 40);
        idx &= self.mask;
        while (self.keys[idx] != 0) {
            if (self.keys[idx] == eid) return true;
            idx = (idx + 1) & self.mask;
        }
        return false;
    }
};

const RenameEntry = struct {
    node_id: u32,
    clock: u64,
    replica: u16,
    sym_hash: u32,
    tombstoned: bool,
};

const GuardMode = enum {
    malm_z3,
    dsu,
    diff_check,
};

const ProjStats = struct {
    primary: u32 = 0,
    tombstoned: u32 = 0,
    ref_conflicts: u32 = 0,
    cycle_conflicts: u32 = 0,
    slot_conflicts: u32 = 0,
    rename_resolved: u32 = 0,
    rename_conflicts: u32 = 0,
    unrooted: u32 = 0,
    deep_walks_gt2: u32 = 0,
    deep_cycles_ge4: u32 = 0,
};

const Scratch = struct {
    parent_of: []u32,
    uf: []u32,
    slot_keys: []u128,
    // For BFS unrooted reachability (CSR adjacency)
    child_head: []u32,
    child_next: []u32,
    child_node: []u32,
    bfs_queue: []u32,
    rooted: []u8,
    active_node: []u8,
    // For MV-Reg rename resolution
    ren_best_clk: []u64,
    ren_count: []u16,
    ren_sym: []u32,
};

fn initScratch(alloc: std.mem.Allocator, n_nodes: u32, max_edges: usize, slot_cap: usize) !Scratch {
    return .{
        .parent_of = try alloc.alloc(u32, n_nodes),
        .uf = try alloc.alloc(u32, n_nodes),
        .slot_keys = try alloc.alloc(u128, slot_cap),
        .child_head = try alloc.alloc(u32, n_nodes),
        .child_next = try alloc.alloc(u32, max_edges),
        .child_node = try alloc.alloc(u32, max_edges),
        .bfs_queue = try alloc.alloc(u32, n_nodes),
        .rooted = try alloc.alloc(u8, n_nodes),
        .active_node = try alloc.alloc(u8, n_nodes),
        .ren_best_clk = try alloc.alloc(u64, n_nodes),
        .ren_count = try alloc.alloc(u16, n_nodes),
        .ren_sym = try alloc.alloc(u32, n_nodes),
    };
}

fn freeScratch(alloc: std.mem.Allocator, sc: *Scratch) void {
    alloc.free(sc.parent_of);
    alloc.free(sc.uf);
    alloc.free(sc.slot_keys);
    alloc.free(sc.child_head);
    alloc.free(sc.child_next);
    alloc.free(sc.child_node);
    alloc.free(sc.bfs_queue);
    alloc.free(sc.rooted);
    alloc.free(sc.active_node);
    alloc.free(sc.ren_best_clk);
    alloc.free(sc.ren_count);
    alloc.free(sc.ren_sym);
}

inline fn slotHashKey(parent: u32, pos_rank: u64, pos_origin: u64) u128 {
    // 128-bit exact key mixing parent, pos_rank, pos_origin (nonzero guaranteed by | 1 bit if needed)
    const hi: u128 = (@as(u128, parent) << 96) | (@as(u128, pos_origin & 0xffffffff) << 64);
    const lo: u128 = @as(u128, pos_rank) ^ (@as(u128, pos_origin >> 32) << 48);
    const k = hi | lo;
    return if (k == 0) 1 else k;
}

fn measureCycleDepth(parents: []const u32, parent_id: u32, child_id: u32) u32 {
    if (parent_id == child_id) return 1;
    var cur = parent_id;
    var hops: u32 = 1;
    while (cur != core.NO_PARENT and cur < parents.len and hops <= parents.len) {
        const nxt = parents[cur];
        hops += 1;
        if (nxt == child_id) return hops;
        cur = nxt;
    }
    return 0;
}

fn projectFull(
    edges: []core.EdgeKey,
    tombstones: *const EidSet,
    renames: []const RenameEntry,
    n_nodes: u32,
    sc: *Scratch,
    mode: GuardMode,
) ProjStats {
    std.mem.sort(core.EdgeKey, edges, {}, edgeDescLess);

    @memset(sc.parent_of[0..n_nodes], core.NO_PARENT);
    if (mode != .malm_z3) {
        for (0..n_nodes) |i| sc.uf[i] = @intCast(i);
    }
    @memset(sc.slot_keys, 0);
    @memset(sc.child_head[0..n_nodes], core.NO_PARENT);
    @memset(sc.rooted[0..n_nodes], 0);
    @memset(sc.active_node[0..n_nodes], 0);
    sc.active_node[0] = 1;

    const slot_mask = sc.slot_keys.len - 1;
    var st = ProjStats{};
    var adj_len: u32 = 0;

    for (edges) |e| {
        const is_tomb = tombstones.contains(packEid(e.clock, e.replica));
        if (is_tomb) {
            const cls = core.classify_edge(true, false, false, false, false);
            if (cls == core.EDGE_TOMBSTONED) st.tombstoned += 1;
            continue;
        }
        sc.active_node[e.parent] = 1;
        sc.active_node[e.child] = 1;

        const target_is_root = (e.child == 0);
        const has_primary = (!target_is_root and sc.parent_of[e.child] != core.NO_PARENT);
        var creates_cycle = false;
        if (!target_is_root and !has_primary) {
            switch (mode) {
                .malm_z3 => {
                    creates_cycle = core.would_create_cycle(sc.parent_of[0..n_nodes], e.parent, e.child);
                },
                .dsu => {
                    creates_cycle = (ufFind(sc.uf, e.parent) == ufFind(sc.uf, e.child));
                },
                .diff_check => {
                    // Track when ancestor walk genuinely enters the inductive loop (> 2 hops!)
                    if (e.parent != e.child and e.parent != core.NO_PARENT and e.parent < n_nodes) {
                        const p1 = sc.parent_of[e.parent];
                        if (p1 != e.child and p1 != core.NO_PARENT and p1 < n_nodes) {
                            const p2 = sc.parent_of[p1];
                            if (p2 != e.child and p2 != core.NO_PARENT and p2 < n_nodes) {
                                st.deep_walks_gt2 += 1;
                            }
                        }
                    }
                    const dsu_cyc = (ufFind(sc.uf, e.parent) == ufFind(sc.uf, e.child));
                    const malm_cyc = core.would_create_cycle(sc.parent_of[0..n_nodes], e.parent, e.child);
                    if (dsu_cyc != malm_cyc) {
                        @panic("DSU cycle guard disagreed with Z3-verified Malm would_create_cycle!");
                    }
                    creates_cycle = malm_cyc;
                    if (creates_cycle) {
                        const depth = measureCycleDepth(sc.parent_of[0..n_nodes], e.parent, e.child);
                        if (depth >= 4) st.deep_cycles_ge4 += 1;
                    }
                },
            }
        }

        // Open-addressed slot occupancy check over exact (parent, pos_rank, pos_origin)
        const sk = slotHashKey(e.parent, e.pos_rank, e.pos_origin);
        const h0: u64 = @truncate((sk ^ (sk >> 64)) *% 0x9e3779b97f4a7c15);
        var idx: usize = @intCast((h0 >> 40) & slot_mask);
        var slot_occ = false;
        while (sc.slot_keys[idx] != 0) {
            if (sc.slot_keys[idx] == sk) {
                slot_occ = true;
                break;
            }
            idx = (idx + 1) & slot_mask;
        }

        const cls = core.classify_edge(false, target_is_root, has_primary, creates_cycle, slot_occ);
        switch (cls) {
            core.EDGE_PRIMARY => {
                sc.parent_of[e.child] = e.parent;
                if (mode != .malm_z3) {
                    sc.uf[ufFind(sc.uf, e.child)] = ufFind(sc.uf, e.parent);
                }
                if (!slot_occ) sc.slot_keys[idx] = sk;
                // Record adjacency edge for BFS unrooted reachability
                sc.child_node[adj_len] = e.child;
                sc.child_next[adj_len] = sc.child_head[e.parent];
                sc.child_head[e.parent] = adj_len;
                adj_len += 1;
                st.primary += 1;
            },
            core.EDGE_SLOT_CONFLICT => {
                sc.parent_of[e.child] = e.parent;
                if (mode != .malm_z3) {
                    sc.uf[ufFind(sc.uf, e.child)] = ufFind(sc.uf, e.parent);
                }
                sc.child_node[adj_len] = e.child;
                sc.child_next[adj_len] = sc.child_head[e.parent];
                sc.child_head[e.parent] = adj_len;
                adj_len += 1;
                st.primary += 1;
                st.slot_conflicts += 1;
            },
            core.EDGE_REF_CONFLICT => st.ref_conflicts += 1,
            core.EDGE_CYCLE_CONFLICT => st.cycle_conflicts += 1,
            else => {},
        }
    }

    // MV-Reg Rename resolution pass
    if (renames.len > 0) {
        for (renames) |r| {
            sc.ren_best_clk[r.node_id] = 0;
            sc.ren_count[r.node_id] = 0;
            sc.ren_sym[r.node_id] = 0;
        }
        for (renames) |r| {
            if (r.tombstoned) continue;
            const nid = r.node_id;
            const prev_cnt = sc.ren_count[nid];
            sc.ren_count[nid] = prev_cnt + 1;
            const score: u64 = (r.clock << 16) | @as(u64, r.replica);
            if (prev_cnt == 0 or score > sc.ren_best_clk[nid]) {
                sc.ren_best_clk[nid] = score;
                sc.ren_sym[nid] = r.sym_hash;
            }
        }
        for (renames) |r| {
            if (r.tombstoned) continue;
            const nid = r.node_id;
            const c = sc.ren_count[nid];
            if (c > 0) {
                st.rename_resolved += 1;
                if (c > 1) st.rename_conflicts += 1;
                sc.ren_count[nid] = 0; // count each node once
            }
        }
    }

    // Unrooted node reachability pass: BFS from ROOT (0)
    var q_head: usize = 0;
    var q_tail: usize = 0;
    sc.rooted[0] = 1;
    sc.bfs_queue[q_tail] = 0;
    q_tail += 1;
    while (q_head < q_tail) {
        const cur = sc.bfs_queue[q_head];
        q_head += 1;
        var ei = sc.child_head[cur];
        while (ei != core.NO_PARENT) {
            const ch = sc.child_node[ei];
            if (sc.rooted[ch] == 0) {
                sc.rooted[ch] = 1;
                sc.bfs_queue[q_tail] = ch;
                q_tail += 1;
            }
            ei = sc.child_next[ei];
        }
    }
    for (1..n_nodes) |i| {
        if (sc.active_node[i] != 0 and sc.rooted[i] == 0) {
            st.unrooted += 1;
        }
    }

    return st;
}

const XorShift = struct {
    s: u64,
    fn next(self: *XorShift) u64 {
        var x = self.s;
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        self.s = x;
        return x;
    }
};

pub fn main() !void {
    const alloc = std.heap.page_allocator;
    writeStdout("========================================================================\n");
    writeStdout("RUNA Native Zig Deep-Forest Fuzzer & Full-Pipeline Benchmark\n");
    writeStdout("Importing Z3-Verified grove_core_malm.zig (Fractional PosKey + Slice Guard)\n");
    writeStdout("========================================================================\n");

    // 1. Differential Fuzzer: 500 random deep-forest graphs verifying DSU == Z3-Malm `would_create_cycle`
    //    Specifically tests chains of depth 6..40 so the inductive loop past hop 2 is heavily exercised!
    {
        var rng = XorShift{ .s = 0x20260606deadbeef };
        const n_graphs: usize = 500;
        var total_edges: u64 = 0;
        var total_deep_walks: u64 = 0;
        var total_deep_cycles: u64 = 0;
        var total_cycles: u64 = 0;
        var total_tombs: u64 = 0;

        var tomb_buf: [1024]u64 = undefined;
        var tomb_set = EidSet{ .keys = &tomb_buf, .mask = tomb_buf.len - 1 };
        var edges_buf: [512]core.EdgeKey = undefined;
        var sc = try initScratch(alloc, 128, 512, 2048);
        defer freeScratch(alloc, &sc);

        for (0..n_graphs) |g| {
            const n: u32 = @intCast(20 + (rng.next() % 100)); // 20..119 nodes
            const chain_len: u32 = @min(n - 2, @as(u32, @intCast(6 + (rng.next() % 35)))); // depth 6..40!
            tomb_set.clear();
            var m: usize = 0;
            // Build forced deep chain 0 -> 1 -> 2 -> ... -> chain_len (high base clocks so chain wins!)
            for (1..chain_len + 1) |i| {
                edges_buf[m] = .{
                    .clock = @intCast(1000 + i),
                    .replica = 0,
                    .parent = @intCast(i - 1),
                    .pos_rank = POS_STRIDE,
                    .pos_origin = 0,
                    .child = @intCast(i),
                };
                m += 1;
            }
            // Attach remaining nodes randomly to existing tree
            for (chain_len + 1..n) |i| {
                const p: u32 = @intCast(rng.next() % i);
                edges_buf[m] = .{
                    .clock = @intCast(1000 + i),
                    .replica = 0,
                    .parent = p,
                    .pos_rank = @as(u64, @intCast((i % 8) + 1)) * POS_STRIDE,
                    .pos_origin = 0,
                    .child = @intCast(i),
                };
                m += 1;
            }
            // Inject deep closing edges (depth >= 4): tombstone old edge of ancestor `a`,
            // then try moving `a` under deep descendant `d`!
            const n_deep_attempts: usize = 4;
            for (0..n_deep_attempts) |k| {
                const a: u32 = @intCast(1 + (rng.next() % (chain_len - 4)));
                const d: u32 = @intCast(a + 3 + (rng.next() % (chain_len - a - 2)));
                // Tombstone original edge to `a` (clock = 1000 + a, rep = 0)
                tomb_set.insert(packEid(1000 + a, 0));
                edges_buf[m] = .{
                    .clock = @intCast(500 + k), // lower than chain edges so chain wins, `d -> a` closes deep cycle!
                    .replica = @intCast(1 + (k % 3)),
                    .parent = d,
                    .pos_rank = POS_STRIDE,
                    .pos_origin = core.pack_pos_origin(@intCast(1 + (k % 3)), @intCast(g * 10 + k)),
                    .child = a,
                };
                m += 1;
            }
            // Plus random concurrent moves / mutual moves / fractional sibling inserts
            const n_rand: usize = 16;
            for (0..n_rand) |k| {
                const p: u32 = @intCast(1 + (rng.next() % (n - 1)));
                const c: u32 = @intCast(1 + (rng.next() % (n - 1)));
                if (k < 4) tomb_set.insert(packEid(1000 + c, 0));
                const lo = core.PosKey{ .rank = POS_STRIDE, .agent = 0, .seq = 0 };
                const hi = core.PosKey{ .rank = 2 * POS_STRIDE, .agent = 0, .seq = 0 };
                const mid = core.pos_between(lo, hi, @intCast(1 + (k % 4)), @intCast(k + 1));
                edges_buf[m] = .{
                    .clock = @intCast(2000 + k),
                    .replica = @intCast(1 + (k % 4)),
                    .parent = p,
                    .pos_rank = mid.rank,
                    .pos_origin = core.pack_pos_origin(mid.agent, mid.seq),
                    .child = c,
                };
                m += 1;
            }

            const st = projectFull(edges_buf[0..m], &tomb_set, &.{}, n, &sc, .diff_check);
            total_edges += m;
            total_deep_walks += st.deep_walks_gt2;
            total_deep_cycles += st.deep_cycles_ge4;
            total_cycles += st.cycle_conflicts;
            total_tombs += st.tombstoned;
        }
        printFmt("[DiffFuzz 500 deep-forest graphs] edges={d} deep_walks(>2 hops)={d} deep_cycles(>=4 hops)={d} total_cycles={d} tombs={d} (DSU == Z3-Malm 100%)\n", .{
            total_edges, total_deep_walks, total_deep_cycles, total_cycles, total_tombs,
        });
        if (total_deep_walks < 500 or total_deep_cycles < 200) {
            @panic("Deep-forest differential fuzzer failed to exercise >2-hop ancestor walks & >=4-hop cycles!");
        }
    }

    // 2. Full-Pipeline Scaling Benchmarks: BOTH Z3-Malm Guard AND DSU Guard
    //    Includes: tombstones, fractional sibling inserts, mutual moves/cycles, MV-Reg renames, unrooted BFS!
    const sizes = [_]u32{ 100, 1000, 5000, 20000 };
    const trials: usize = 51;

    for (sizes) |n_nodes| {
        const extra_ops: usize = 60;
        const n_edges: usize = (n_nodes - 1) + extra_ops;
        const orig_edges = try alloc.alloc(core.EdgeKey, n_edges);
        defer alloc.free(orig_edges);
        const work_edges = try alloc.alloc(core.EdgeKey, n_edges);
        defer alloc.free(work_edges);

        const tomb_buf = try alloc.alloc(u64, 4096);
        defer alloc.free(tomb_buf);
        var tomb_set = EidSet{ .keys = tomb_buf, .mask = tomb_buf.len - 1 };
        tomb_set.clear();

        var renames_buf: [20]RenameEntry = undefined;
        var n_renames: usize = 0;

        // Base realistic 4-ary AST tree with fractional PosKey stride
        for (1..n_nodes) |i| {
            orig_edges[i - 1] = .{
                .clock = @intCast(i),
                .replica = 0,
                .parent = @intCast((i - 1) / 4),
                .pos_rank = @as(u64, @intCast(((i - 1) % 4) + 1)) * POS_STRIDE,
                .pos_origin = 0,
                .child = @intCast(i),
            };
        }

        var idx: usize = n_nodes - 1;
        var clk: u64 = @as(u64, n_nodes) + 100;

        // (a) 4 mutual-move pairs (8 edges, tombstoning original root/parent edges -> 4 cycles + unrooted nodes!)
        for (0..4) |pair| {
            const a: u32 = @intCast(5 + pair * 6);
            const b: u32 = @intCast(6 + pair * 6);
            tomb_set.insert(packEid(a, 0));
            tomb_set.insert(packEid(b, 0));
            orig_edges[idx] = .{ .clock = clk, .replica = 1, .parent = a, .pos_rank = POS_STRIDE, .pos_origin = 0, .child = b };
            idx += 1;
            orig_edges[idx] = .{ .clock = clk, .replica = 2, .parent = b, .pos_rank = POS_STRIDE, .pos_origin = 0, .child = a };
            idx += 1;
            clk += 1;
        }
        // (b) 2 three-way cycles (6 edges, tombstoning originals -> 2 more cycles!)
        for (0..2) |tri| {
            const a: u32 = @intCast(40 + tri * 8);
            const b: u32 = @intCast(41 + tri * 8);
            const c: u32 = @intCast(42 + tri * 8);
            tomb_set.insert(packEid(a, 0));
            tomb_set.insert(packEid(b, 0));
            tomb_set.insert(packEid(c, 0));
            orig_edges[idx] = .{ .clock = clk, .replica = 1, .parent = a, .pos_rank = POS_STRIDE, .pos_origin = 0, .child = b };
            idx += 1;
            orig_edges[idx] = .{ .clock = clk, .replica = 2, .parent = b, .pos_rank = POS_STRIDE, .pos_origin = 0, .child = c };
            idx += 1;
            orig_edges[idx] = .{ .clock = clk, .replica = 3, .parent = c, .pos_rank = POS_STRIDE, .pos_origin = 0, .child = a };
            idx += 1;
            clk += 1;
        }
        // (c) 16 concurrent fractional sibling inserts (8 pairs into the SAME gap using core.pos_between!)
        for (0..8) |k| {
            const parent: u32 = @intCast(1 + (k % @min(@as(u32, 16), n_nodes - 1)));
            const lo = core.PosKey{ .rank = POS_STRIDE, .agent = 0, .seq = 0 };
            const hi = core.PosKey{ .rank = 2 * POS_STRIDE, .agent = 0, .seq = 0 };
            const pa = core.pos_between(lo, hi, 1, @intCast(k + 1));
            const pb = core.pos_between(lo, hi, 2, @intCast(k + 1));
            const c1: u32 = @intCast(n_nodes - 1 - (k * 2) % @min(@as(u32, 32), n_nodes - 2));
            const c2: u32 = @intCast(n_nodes - 2 - (k * 2) % @min(@as(u32, 32), n_nodes - 2));
            orig_edges[idx] = .{ .clock = clk, .replica = 1, .parent = parent, .pos_rank = pa.rank, .pos_origin = core.pack_pos_origin(pa.agent, pa.seq), .child = c1 };
            idx += 1;
            orig_edges[idx] = .{ .clock = clk, .replica = 2, .parent = parent, .pos_rank = pb.rank, .pos_origin = core.pack_pos_origin(pb.agent, pb.seq), .child = c2 };
            idx += 1;
            clk += 1;
        }
        // (d) Remaining 30 concurrent moves & same-slot conflicts
        var rng = XorShift{ .s = @as(u64, 0x123456789abcdef) +% n_nodes };
        while (idx < n_edges) {
            const p: u32 = @intCast(1 + (rng.next() % (n_nodes - 1)));
            const c: u32 = @intCast(1 + ((rng.next() >> 16) % (n_nodes - 1)));
            if ((idx & 1) == 0 and c > 60) tomb_set.insert(packEid(c, 0));
            orig_edges[idx] = .{
                .clock = clk,
                .replica = @intCast(1 + (idx % 4)),
                .parent = p,
                .pos_rank = @as(u64, @intCast((idx % 4) + 1)) * POS_STRIDE,
                .pos_origin = 0,
                .child = c,
            };
            idx += 1;
            clk += 1;
        }
        // (e) 14 MV-Reg renames (10 clean renames + 2 pairs of concurrent competing renames!)
        for (0..10) |k| {
            renames_buf[n_renames] = .{ .node_id = @intCast(2 + k), .clock = clk + k, .replica = 2, .sym_hash = @intCast(0xabc0 + k), .tombstoned = false };
            n_renames += 1;
        }
        for (0..2) |k| {
            const target: u32 = @intCast(20 + k);
            renames_buf[n_renames] = .{ .node_id = target, .clock = clk + 50, .replica = 1, .sym_hash = @intCast(0xdef0 + k), .tombstoned = false };
            n_renames += 1;
            renames_buf[n_renames] = .{ .node_id = target, .clock = clk + 50, .replica = 2, .sym_hash = @intCast(0xbeef + k), .tombstoned = false };
            n_renames += 1;
        }

        const slot_cap: usize = if (n_nodes <= 1000) 4096 else if (n_nodes <= 5000) 16384 else 65536;
        var sc = try initScratch(alloc, n_nodes, n_edges, slot_cap);
        defer freeScratch(alloc, &sc);

        // Verify Z3-Malm == DSU on this exact benchmark graph before timing!
        @memcpy(work_edges, orig_edges);
        const st_malm_chk = projectFull(work_edges, &tomb_set, renames_buf[0..n_renames], n_nodes, &sc, .malm_z3);
        @memcpy(work_edges, orig_edges);
        const st_dsu_chk = projectFull(work_edges, &tomb_set, renames_buf[0..n_renames], n_nodes, &sc, .dsu);
        if (st_malm_chk.primary != st_dsu_chk.primary or
            st_malm_chk.cycle_conflicts != st_dsu_chk.cycle_conflicts or
            st_malm_chk.ref_conflicts != st_dsu_chk.ref_conflicts or
            st_malm_chk.unrooted != st_dsu_chk.unrooted)
        {
            @panic("Benchmark graph: Z3-Malm guard and DSU disagreed!");
        }

        // Time BOTH paths: Path A (Z3-Malm cycle guard) and Path B (DSU guard)
        const modes = [_]GuardMode{ .malm_z3, .dsu };
        var med_us: [2]f64 = .{ 0, 0 };
        var p95_us: [2]f64 = .{ 0, 0 };
        for (modes, 0..) |gm, mi| {
            for (0..5) |_| {
                @memcpy(work_edges, orig_edges);
                const s = projectFull(work_edges, &tomb_set, renames_buf[0..n_renames], n_nodes, &sc, gm);
                std.mem.doNotOptimizeAway(s);
            }
            var durs: [trials]u64 = undefined;
            for (0..trials) |t| {
                @memcpy(work_edges, orig_edges);
                const t0 = nowNs();
                const s = projectFull(work_edges, &tomb_set, renames_buf[0..n_renames], n_nodes, &sc, gm);
                const t1 = nowNs();
                std.mem.doNotOptimizeAway(s);
                durs[t] = t1 - t0;
            }
            std.mem.sort(u64, &durs, {}, std.sort.asc(u64));
            med_us[mi] = @as(f64, @floatFromInt(durs[trials / 2])) / 1000.0;
            p95_us[mi] = @as(f64, @floatFromInt(durs[(trials * 95) / 100])) / 1000.0;
        }

        printFmt("[Zig Full-Proj N={d:5} E={d:5}] Z3-Malm med={d:7.2} us (p95={d:7.2}) | DSU med={d:7.2} us (p95={d:7.2}) | prim={d} tomb={d} ref={d} cyc={d} slot={d} ren={d}({d}c) unroot={d}\n", .{
            n_nodes, n_edges,
            med_us[0], p95_us[0],
            med_us[1], p95_us[1],
            st_malm_chk.primary, st_malm_chk.tombstoned, st_malm_chk.ref_conflicts,
            st_malm_chk.cycle_conflicts, st_malm_chk.slot_conflicts,
            st_malm_chk.rename_resolved, st_malm_chk.rename_conflicts, st_malm_chk.unrooted,
        });
    }
}
