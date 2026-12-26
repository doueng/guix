//! Pure oil.nvim diff planner backed by Malm-verified plan_core invariants.
const std = @import("std");
const listing = @import("listing.zig");
const plan_core = @import("plan_core_malm");

pub const OpKind = plan_core.OpKind;

pub const Op = struct {
    kind: OpKind,
    id: u64 = 0,
    from: ?[]u8 = null,
    to: ?[]u8 = null,
    path: ?[]u8 = null,
    entry_kind: listing.Kind = .file,
    blob: ?[]u8 = null,

    pub fn deinit(self: *Op, alloc: std.mem.Allocator) void {
        if (self.from) |s| alloc.free(s);
        if (self.to) |s| alloc.free(s);
        if (self.path) |s| alloc.free(s);
        if (self.blob) |b| alloc.free(b);
    }

    pub fn formatLabel(self: *const Op, alloc: std.mem.Allocator) ![]u8 {
        return switch (self.kind) {
            .delete => std.fmt.allocPrint(alloc, "DELETE {s}", .{self.path.?}),
            .move => std.fmt.allocPrint(alloc, "MOVE {s} -> {s}", .{ self.from.?, self.to.? }),
            .copy => std.fmt.allocPrint(alloc, "COPY {s} -> {s}", .{ self.from.?, self.to.? }),
            .create_dir => std.fmt.allocPrint(alloc, "CREATE {s}/", .{self.path.?}),
            .create_file => std.fmt.allocPrint(alloc, "CREATE {s}", .{self.path.?}),
            .create_blob => std.fmt.allocPrint(alloc, "SAVE {s} ({d} B)", .{ self.path.?, if (self.blob) |b| b.len else 0 }),
        };
    }
};

pub const PlanError = struct {
    dir: []u8,
    line: ?usize,
    message: []u8,

    pub fn deinit(self: *PlanError, alloc: std.mem.Allocator) void {
        alloc.free(self.dir);
        alloc.free(self.message);
    }
};

pub const PlanResult = struct {
    ops: std.ArrayList(Op) = .empty,
    errors: std.ArrayList(PlanError) = .empty,

    pub fn deinit(self: *PlanResult, alloc: std.mem.Allocator) void {
        for (self.ops.items) |*op| op.deinit(alloc);
        self.ops.deinit(alloc);
        for (self.errors.items) |*e| e.deinit(alloc);
        self.errors.deinit(alloc);
    }

    pub fn hasDeletes(self: *const PlanResult) bool {
        for (self.ops.items) |op| {
            if (op.kind == .delete) return true;
        }
        return false;
    }
};

pub const DirBuffer = struct {
    dir: []const u8,
    text: []const u8,
};

fn validateComp(name: []const u8) plan_core.PlanErrorKind {
    const is_dot = std.mem.eql(u8, name, ".");
    const is_dotdot = std.mem.eql(u8, name, "..");
    const has_nul = std.mem.indexOfScalar(u8, name, 0) != null;
    const has_slash = std.mem.indexOfScalar(u8, name, '/') != null;
    return plan_core.validate_component(@intCast(name.len), is_dot, is_dotdot, has_nul, has_slash);
}

fn errText(k: plan_core.PlanErrorKind) []const u8 {
    return switch (k) {
        .ok => "",
        .empty_name => "empty name",
        .dot_name => "'.' or '..' is not a usable name",
        .nul_byte => "name contains NUL",
        .has_slash => "name contains '/'",
        .kind_mismatch => "cannot change between file and directory",
        .duplicate_name => "duplicate name in directory",
        .hidden_collision => "target already exists (hidden)",
        .unknown_id => "unknown entry id",
    };
}

const Occurrence = struct {
    dir: []const u8,
    line: listing.ParsedLine,
};

/// Compute an ordered plan (deletes, moves, copies, creates) from snapshot + edited buffers.
pub fn computePlan(
    alloc: std.mem.Allocator,
    snap: *const listing.Snapshot,
    buffers: []const DirBuffer,
) !PlanResult {
    var res: PlanResult = .{};
    errdefer res.deinit(alloc);

    var parsed_by_dir = try alloc.alloc(std.ArrayList(listing.ParsedLine), buffers.len);
    for (parsed_by_dir) |*p| p.* = .empty;
    defer {
        for (parsed_by_dir) |*p| p.deinit(alloc);
        alloc.free(parsed_by_dir);
    }

    var occurrences: std.AutoHashMapUnmanaged(u64, std.ArrayList(Occurrence)) = .empty;
    defer {
        var it = occurrences.valueIterator();
        while (it.next()) |lst| lst.deinit(alloc);
        occurrences.deinit(alloc);
    }

    // 1. Parse and validate each line.
    for (buffers, 0..) |buf, bi| {
        const ds = snap.dirs.get(buf.dir);
        if (ds == null) {
            try res.errors.append(alloc, .{
                .dir = try alloc.dupe(u8, buf.dir),
                .line = null,
                .message = try alloc.dupe(u8, "directory was never read"),
            });
            continue;
        }
        var line_no: usize = 0;
        var it = std.mem.splitScalar(u8, buf.text, '\n');
        while (it.next()) |raw| {
            line_no += 1;
            const pl = listing.parseLine(line_no, raw) orelse continue;
            try parsed_by_dir[bi].append(alloc, pl);
            if (pl.id) |id| {
                const entry_opt = snap.entry(id);
                const comp_err = validateComp(pl.name);
                const kerr = plan_core.validate_known_line(
                    comp_err,
                    entry_opt != null,
                    pl.dir,
                    if (entry_opt) |e| e.isDir() else false,
                );
                if (kerr != .ok) {
                    try res.errors.append(alloc, .{
                        .dir = try alloc.dupe(u8, buf.dir),
                        .line = pl.number,
                        .message = try alloc.dupe(u8, errText(kerr)),
                    });
                } else {
                    const gop = try occurrences.getOrPut(alloc, id);
                    if (!gop.found_existing) gop.value_ptr.* = .empty;
                    try gop.value_ptr.append(alloc, .{ .dir = buf.dir, .line = pl });
                }
            } else {
                var pit = std.mem.splitScalar(u8, pl.name, '/');
                while (pit.next()) |part| {
                    const ce = validateComp(part);
                    if (ce != .ok) {
                        try res.errors.append(alloc, .{
                            .dir = try alloc.dupe(u8, buf.dir),
                            .line = pl.number,
                            .message = try alloc.dupe(u8, errText(ce)),
                        });
                        break;
                    }
                }
            }
        }
    }

    // 2. Check duplicate names and hidden collisions per directory.
    for (buffers, 0..) |buf, bi| {
        const ds = snap.dirs.get(buf.dir) orelse continue;
        const Claim = struct { mergeable_dir: bool, line: usize };
        var claimed: std.StringHashMapUnmanaged(Claim) = .empty;
        defer claimed.deinit(alloc);

        for (parsed_by_dir[bi].items) |pl| {
            var first: []const u8 = pl.name;
            var mergeable = false;
            if (pl.id == null) {
                if (std.mem.indexOfScalar(u8, pl.name, '/')) |slash| {
                    first = pl.name[0..slash];
                    mergeable = true;
                } else {
                    mergeable = pl.dir;
                }
            }
            if (ds.hidden.contains(first)) {
                try res.errors.append(alloc, .{
                    .dir = try alloc.dupe(u8, buf.dir),
                    .line = pl.number,
                    .message = try std.fmt.allocPrint(alloc, "'{s}' already exists (hidden)", .{first}),
                });
            }
            if (claimed.get(first)) |prev| {
                if (!(mergeable and prev.mergeable_dir)) {
                    try res.errors.append(alloc, .{
                        .dir = try alloc.dupe(u8, buf.dir),
                        .line = pl.number,
                        .message = try std.fmt.allocPrint(alloc, "'{s}' is also on line {d}", .{ first, prev.line }),
                    });
                }
            } else {
                try claimed.put(alloc, first, .{ .mergeable_dir = mergeable, .line = pl.number });
            }
        }
    }

    if (res.errors.items.len > 0) return res;

    // 3. Emit Deletes (entries shown in any edited dir buffer that no longer occur anywhere).
    for (buffers) |buf| {
        const ds = snap.dirs.get(buf.dir) orelse continue;
        for (ds.entries.items) |e| {
            if (!occurrences.contains(e.id)) {
                try res.ops.append(alloc, .{
                    .kind = .delete,
                    .id = e.id,
                    .path = try listing.joinPath(alloc, e.dir, e.name),
                    .entry_kind = e.kind,
                });
            }
        }
    }

    // 4. Emit Moves and Copies for known ids.
    var occ_it = occurrences.iterator();
    while (occ_it.next()) |kv| {
        const id = kv.key_ptr.*;
        const e = snap.entry(id) orelse continue;
        const occs = kv.value_ptr.items;
        const src_path = try listing.joinPath(alloc, e.dir, e.name);
        defer alloc.free(src_path);

        // Check if original location is still present.
        var has_orig = false;
        for (occs) |o| {
            if (std.mem.eql(u8, o.dir, e.dir) and std.mem.eql(u8, o.line.name, e.name)) {
                has_orig = true;
                break;
            }
        }
        var moved = false;
        for (occs) |o| {
            if (std.mem.eql(u8, o.dir, e.dir) and std.mem.eql(u8, o.line.name, e.name)) continue;
            const dst_path = try listing.joinPath(alloc, o.dir, o.line.name);
            if (!has_orig and !moved) {
                moved = true;
                try res.ops.append(alloc, .{
                    .kind = .move,
                    .id = id,
                    .from = try alloc.dupe(u8, src_path),
                    .to = dst_path,
                    .entry_kind = e.kind,
                });
            } else {
                try res.ops.append(alloc, .{
                    .kind = .copy,
                    .id = id,
                    .from = try alloc.dupe(u8, src_path),
                    .to = dst_path,
                    .entry_kind = e.kind,
                });
            }
        }
    }

    // 5. Emit Creates for lines with no id.
    for (buffers, 0..) |buf, bi| {
        for (parsed_by_dir[bi].items) |pl| {
            if (pl.id != null) continue;
            const full = try listing.joinPath(alloc, buf.dir, pl.name);
            try res.ops.append(alloc, .{
                .kind = if (pl.dir) .create_dir else .create_file,
                .path = full,
                .entry_kind = if (pl.dir) .dir else .file,
            });
        }
    }

    return res;
}

/// Stage a drag-and-drop file list (Chrome -> oilfm) as a standard confirmable plan.
pub fn planFileDrop(
    alloc: std.mem.Allocator,
    target_dir: []const u8,
    src_paths: []const []const u8,
    is_move: bool,
) !PlanResult {
    var res: PlanResult = .{};
    errdefer res.deinit(alloc);
    for (src_paths) |sp| {
        const base = std.fs.path.basename(sp);
        if (validateComp(base) != .ok) continue;
        const dst = try listing.joinPath(alloc, target_dir, base);
        if (std.mem.eql(u8, sp, dst)) {
            alloc.free(dst);
            continue;
        }
        try res.ops.append(alloc, .{
            .kind = if (is_move) .move else .copy,
            .from = try alloc.dupe(u8, sp),
            .to = dst,
        });
    }
    return res;
}

/// Stage a raw dropped image blob (Chrome webpage image -> oilfm) as a confirmable create_blob op.
pub fn planBlobDrop(
    alloc: std.mem.Allocator,
    target_dir: []const u8,
    filename: []const u8,
    bytes: []const u8,
) !PlanResult {
    var res: PlanResult = .{};
    errdefer res.deinit(alloc);
    const full = try listing.joinPath(alloc, target_dir, filename);
    try res.ops.append(alloc, .{
        .kind = .create_blob,
        .path = full,
        .blob = try alloc.dupe(u8, bytes),
    });
    return res;
}
