//! Struct-of-Arrays (SoA) flat file/hierarchy tree with O(log N) Fenwick visible-row
//! indexing — inspired directly by `@pierre/trees`.
//!
//! Scales to 1,000,000+ nodes with contiguous cache-friendly arrays, O(1) subtree
//! bounds via preorder `subtree_end`, O(log N) expand/collapse toggling, and O(log N)
//! virtual viewport lookup (`visibleAt(k)`).
const std = @import("std");

pub const NO_PARENT: u32 = std.math.maxInt(u32);

pub const NodeFlags = packed struct(u8) {
    is_dir: bool = false,
    expanded: bool = false,
    visible: bool = true,
    _pad: u5 = 0,
};

pub const SoaTree = struct {
    gpa: std.mem.Allocator,
    parent: std.ArrayListUnmanaged(u32) = .empty,
    depth: std.ArrayListUnmanaged(u16) = .empty,
    /// Exclusive preorder end index of this node's subtree (computed by `finalize`).
    subtree_end: std.ArrayListUnmanaged(u32) = .empty,
    flags: std.ArrayListUnmanaged(NodeFlags) = .empty,
    name_off: std.ArrayListUnmanaged(u32) = .empty,
    name_len: std.ArrayListUnmanaged(u16) = .empty,
    name_arena: std.ArrayListUnmanaged(u8) = .empty,
    /// 1-based Fenwick BIT of visible nodes (`bit[0]` unused, `len == count + 1`).
    vis_bit: std.ArrayListUnmanaged(i64) = .empty,
    visible_total: usize = 0,

    pub fn init(gpa: std.mem.Allocator) SoaTree {
        return .{ .gpa = gpa };
    }

    pub fn deinit(self: *SoaTree) void {
        self.parent.deinit(self.gpa);
        self.depth.deinit(self.gpa);
        self.subtree_end.deinit(self.gpa);
        self.flags.deinit(self.gpa);
        self.name_off.deinit(self.gpa);
        self.name_len.deinit(self.gpa);
        self.name_arena.deinit(self.gpa);
        self.vis_bit.deinit(self.gpa);
    }

    pub inline fn len(self: *const SoaTree) usize {
        return self.parent.items.len;
    }

    pub inline fn nameOf(self: *const SoaTree, idx: usize) []const u8 {
        const off = self.name_off.items[idx];
        const l = self.name_len.items[idx];
        return self.name_arena.items[off .. off + l];
    }

    /// Append a node in preorder (parent must precede child). Call `finalize()` once
    /// after adding nodes to compute `subtree_end` and build the Fenwick BIT in O(N).
    pub fn appendNode(self: *SoaTree, parent_idx: u32, node_depth: u16, name: []const u8, is_dir: bool, expanded: bool) !u32 {
        const idx: u32 = @intCast(self.parent.items.len);
        const off: u32 = @intCast(self.name_arena.items.len);
        try self.name_arena.appendSlice(self.gpa, name);
        try self.parent.append(self.gpa, parent_idx);
        try self.depth.append(self.gpa, node_depth);
        try self.subtree_end.append(self.gpa, idx + 1);
        try self.flags.append(self.gpa, .{ .is_dir = is_dir, .expanded = expanded, .visible = true });
        try self.name_off.append(self.gpa, off);
        try self.name_len.append(self.gpa, @intCast(@min(name.len, std.math.maxInt(u16))));
        return idx;
    }

    fn bitAdd(self: *SoaTree, idx0: usize, delta: i64) void {
        var i: usize = idx0 + 1;
        const n = self.vis_bit.items.len;
        while (i < n) : (i += i & (~i +% 1)) {
            self.vis_bit.items[i] += delta;
        }
    }

    /// Computes preorder `subtree_end`, initial `visible` flags, and O(N) Fenwick BIT.
    pub fn finalize(self: *SoaTree) !void {
        const n = self.parent.items.len;
        // 1. Compute subtree_end in single reverse pass: O(N).
        for (0..n) |i| self.subtree_end.items[i] = @intCast(i + 1);
        var i: usize = n;
        while (i > 0) {
            i -= 1;
            const p = self.parent.items[i];
            if (p != NO_PARENT and p < i) {
                if (self.subtree_end.items[i] > self.subtree_end.items[p]) {
                    self.subtree_end.items[p] = self.subtree_end.items[i];
                }
            }
        }
        // 2. Compute visibility in single forward pass + O(N) Fenwick build.
        try self.vis_bit.resize(self.gpa, n + 1);
        @memset(self.vis_bit.items, 0);
        self.visible_total = 0;
        for (0..n) |idx| {
            const p = self.parent.items[idx];
            const vis = if (p == NO_PARENT) true else (self.flags.items[p].visible and self.flags.items[p].expanded);
            self.flags.items[idx].visible = vis;
            if (vis) {
                self.visible_total += 1;
                self.vis_bit.items[idx + 1] = 1;
            }
        }
        // Linear-time Fenwick tree construction!
        for (1..n + 1) |bi| {
            const parent_bi = bi + (bi & (~bi +% 1));
            if (parent_bi <= n) self.vis_bit.items[parent_bi] += self.vis_bit.items[bi];
        }
    }

    /// Toggle expand/collapse on directory `dir_idx`, updating visibility & Fenwick BIT.
    pub fn toggleDir(self: *SoaTree, dir_idx: usize) void {
        if (dir_idx >= self.flags.items.len) return;
        if (!self.flags.items[dir_idx].is_dir) return;
        const now_exp = !self.flags.items[dir_idx].expanded;
        self.flags.items[dir_idx].expanded = now_exp;
        if (!self.flags.items[dir_idx].visible) return;

        const end: usize = self.subtree_end.items[dir_idx];
        var idx: usize = dir_idx + 1;
        while (idx < end) {
            const p = self.parent.items[idx];
            const want_vis = self.flags.items[p].visible and self.flags.items[p].expanded;
            const cur_vis = self.flags.items[idx].visible;
            if (want_vis != cur_vis) {
                self.flags.items[idx].visible = want_vis;
                if (want_vis) {
                    self.visible_total += 1;
                    self.bitAdd(idx, 1);
                } else {
                    self.visible_total -= 1;
                    self.bitAdd(idx, -1);
                }
                idx += 1;
            } else if (!want_vis) {
                // Entire collapsed sub-branch is already invisible: skip in O(1)!
                idx = self.subtree_end.items[idx];
            } else {
                idx += 1;
            }
        }
    }

    /// O(log N) binary lifting lookup returning the node index for the `rank`-th
    /// visible row (0-based), or null if `rank >= visible_total`.
    pub fn visibleAt(self: *const SoaTree, rank: usize) ?usize {
        if (rank >= self.visible_total) return null;
        const n = self.parent.items.len;
        if (n == 0) return null;
        var bit: usize = 1;
        while (bit <= n / 2) bit <<= 1;

        var pos: usize = 0;
        var acc: usize = 0;
        const target: usize = rank;
        while (bit > 0) : (bit >>= 1) {
            const nxt = pos + bit;
            if (nxt <= n) {
                const v: usize = @intCast(self.vis_bit.items[nxt]);
                if (acc + v <= target) {
                    acc += v;
                    pos = nxt;
                }
            }
        }
        return if (pos < n) pos else null;
    }
};

test "SoaTree differential against linear visibility scan" {
    const alloc = std.testing.allocator;
    var tree = SoaTree.init(alloc);
    defer tree.deinit();

    // Build a 3-level tree of 64 directories + files.
    const root = try tree.appendNode(NO_PARENT, 0, "root", true, true);
    for (0..8) |d1| {
        const p1 = try tree.appendNode(root, 1, "dir1", true, (d1 % 2) == 0);
        for (0..4) |d2| {
            const p2 = try tree.appendNode(p1, 2, "dir2", true, (d2 % 2) == 1);
            for (0..3) |_| {
                _ = try tree.appendNode(p2, 3, "file.zig", false, false);
            }
        }
    }
    try tree.finalize();

    var rng = std.Random.DefaultPrng.init(0x12345678);
    const rand = rng.random();

    for (0..100) |_| {
        const idx = rand.uintLessThan(usize, tree.len());
        tree.toggleDir(idx);

        // Verify every visible rank matches linear scan oracle.
        var oracle_rank: usize = 0;
        for (0..tree.len()) |i| {
            if (tree.flags.items[i].visible) {
                try std.testing.expectEqual(@as(?usize, i), tree.visibleAt(oracle_rank));
                oracle_rank += 1;
            }
        }
        try std.testing.expectEqual(oracle_rank, tree.visible_total);
        try std.testing.expectEqual(@as(?usize, null), tree.visibleAt(oracle_rank));
    }
}
