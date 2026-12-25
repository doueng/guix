//! Kaj over its socket: one connection per watched pane, on which Kaj sends every
//! change by itself, and one short connection per question.
const std = @import("std");
const sys = @import("sys");
const amp = @import("../amp.zig");
const Screen = @import("../screen.zig").Screen;

const Allocator = std.mem.Allocator;

/// Copied from virke's sgtg2.zig, so this builds without it.
pub const MsgHeader = extern struct {
    magic: u16 = 0x4B4A,
    opcode: u16,
    payload_len: u32 = 0,
    req_id: u64 = 0,

    pub const len = 16;
    pub const phone_sub = 0x0301;
    pub const phone_delta = 0x0302;
    pub const phone_input = 0x0303;
    /// A phone_input whose payload is a TERM_INPUT's.
    pub const with_seq: u64 = 1;
};

const max_payload = 4 << 20;

/// A connected socket. Connecting to a Unix socket never waits, so the one
/// thread can do it in place.
pub fn connect(path: []const u8) sys.Error!sys.fd_t {
    var addr: std.os.linux.sockaddr.un = .{ .path = @splat(0) };
    if (path.len >= addr.path.len) return error.NameTooLong;
    @memcpy(addr.path[0..path.len], path);
    const fd = try sys.socket(std.os.linux.AF.UNIX, std.os.linux.SOCK.STREAM | std.os.linux.SOCK.NONBLOCK | std.os.linux.SOCK.CLOEXEC, 0);
    errdefer sys.close(fd);
    try sys.connect(fd, @ptrCast(&addr), @sizeOf(@TypeOf(addr)));
    return fd;
}

/// Reads all there is. False when the other end is gone.
pub fn drain(gpa: Allocator, fd: sys.fd_t, into: *std.ArrayList(u8)) Allocator.Error!bool {
    while (true) {
        try into.ensureUnusedCapacity(gpa, 32 * 1024);
        const n = sys.read(fd, into.unusedCapacitySlice()) catch |e| return e == error.WouldBlock;
        if (n == 0) return false;
        into.items.len += n;
    }
}

/// The stream of one pane.
pub const Sub = struct {
    fd: sys.fd_t = -1,
    pane: u16 = 0,
    /// Added to Kaj's generations, which start over with every connection while
    /// the phone only takes rising ones.
    base: u64 = 0,
    retry_at: u64 = 0,
    rx: std.ArrayList(u8) = .empty,

    pub fn open(s: *Sub, path: []const u8, pane: u16, wall_us: u64) !void {
        s.close();
        s.pane = pane;
        const fd = try connect(path);
        errdefer sys.close(fd);
        var line: [24]u8 = undefined;
        const req = std.fmt.bufPrint(&line, "phone.sub {d}\n", .{pane}) catch unreachable;
        if (try sys.send(fd, req) != req.len) return error.WouldBlock;
        s.fd = fd;
        s.base = wall_us;
    }

    pub fn close(s: *Sub) void {
        if (s.fd >= 0) sys.close(s.fd);
        s.fd = -1;
        s.rx.clearRetainingCapacity();
    }

    pub fn deinit(s: *Sub, gpa: Allocator) void {
        s.close();
        s.rx.deinit(gpa);
    }

    /// Moves what Kaj sent to the screen. An error means the connection is of no
    /// more use, and a new one starts with every row.
    pub fn pump(s: *Sub, gpa: Allocator, screen: *Screen) !void {
        const alive = try drain(gpa, s.fd, &s.rx);
        var at: usize = 0;
        while (s.rx.items.len - at >= MsgHeader.len) {
            const h = std.mem.bytesToValue(MsgHeader, s.rx.items[at..][0..MsgHeader.len]);
            // Kaj refuses a pane that is gone with a line of JSON.
            if (h.magic != 0x4B4A or h.opcode != MsgHeader.phone_delta or h.payload_len > max_payload) return error.Refused;
            if (s.rx.items.len - at - MsgHeader.len < h.payload_len) break;
            const frame = s.rx.items[at + MsgHeader.len ..][0..h.payload_len];
            at += MsgHeader.len + h.payload_len;
            if (frame.len < amp.PhoneDeltaHeader.len) return error.Corrupt;
            const gen_at = @offsetOf(amp.PhoneDeltaHeader, "gen");
            const gen = std.mem.readInt(u64, frame[gen_at..][0..8], .little);
            std.mem.writeInt(u64, frame[gen_at..][0..8], s.base +% gen, .little);
            try screen.apply(frame, @truncate(h.req_id));
            // Kaj holds the next frame back until this one is acknowledged; the
            // phone's own pace is the screen's business.
            try s.write(.{ .opcode = MsgHeader.phone_sub, .req_id = gen }, &.{});
        }
        const rest = s.rx.items.len - at;
        std.mem.copyForwards(u8, s.rx.items[0..rest], s.rx.items[at..]);
        s.rx.shrinkRetainingCapacity(rest);
        if (!alive) return error.Closed;
    }

    pub fn input(s: *Sub, i: amp.Input) !void {
        if (s.fd < 0 or s.pane != i.pane) return;
        var buf: [amp.max_packet]u8 = undefined;
        var w: amp.Writer = .{ .buf = &buf };
        w.int(u16, i.pane);
        w.int(u32, i.seq);
        w.int(u8, i.flags);
        w.int(u16, @intCast(i.bytes.len));
        w.bytes(i.bytes);
        try s.write(.{ .opcode = MsgHeader.phone_input, .req_id = MsgHeader.with_seq }, w.done());
    }

    fn write(s: *Sub, head: MsgHeader, payload: []const u8) !void {
        var buf: [MsgHeader.len + amp.max_packet]u8 = undefined;
        var h = head;
        h.payload_len = @intCast(payload.len);
        @memcpy(buf[0..MsgHeader.len], std.mem.asBytes(&h));
        @memcpy(buf[MsgHeader.len..][0..payload.len], payload);
        const n = MsgHeader.len + payload.len;
        // Half a message would shift every later one, so the caller hangs up.
        if (try sys.send(s.fd, buf[0..n]) != n) return error.WouldBlock;
    }
};

pub const Ask = union(enum) {
    status,
    new_tab,
    close_tab: u16,
    /// Kaj selects by place in the strip, so its status is read first.
    select_tab: u16,

    pub fn parse(gpa: Allocator, body: []const u8) !Ask {
        const Body = struct { op: []const u8, arg: ?u16 = null };
        const p = try std.json.parseFromSlice(Body, gpa, body, .{ .ignore_unknown_fields = true });
        defer p.deinit();
        if (std.mem.eql(u8, p.value.op, "new-tab")) return .new_tab;
        const arg = p.value.arg orelse return error.Refused;
        if (std.mem.eql(u8, p.value.op, "close-tab")) return .{ .close_tab = arg };
        if (std.mem.eql(u8, p.value.op, "select-tab")) return .{ .select_tab = arg };
        return error.Refused;
    }

    pub fn line(a: Ask, buf: []u8) []const u8 {
        return switch (a) {
            .status, .select_tab => "status\n",
            .new_tab => "mx.tab.new\n",
            .close_tab => |id| std.fmt.bufPrint(buf, "tab.close {d}\n", .{id}) catch unreachable,
        };
    }
};

const Tab = struct { id: u32, title: []const u8 = "", cwd: []const u8 = "", cols: u32 = 0, rows: u32 = 0, status: []const u8 = "" };
const Status = struct { active: usize = 0, tabs: []const Tab = &.{} };

/// Kaj's status as the phone reads it: `active` is a pane id, not a place in the strip.
pub fn statusForPhone(gpa: Allocator, raw: []const u8) ![]u8 {
    const p = try std.json.parseFromSlice(Status, gpa, raw, .{ .ignore_unknown_fields = true });
    defer p.deinit();
    const s = p.value;
    return std.json.Stringify.valueAlloc(gpa, .{
        .active = if (s.active < s.tabs.len) s.tabs[s.active].id else null,
        .tabs = s.tabs,
    }, .{});
}

/// The command that selects pane id, given Kaj's status.
pub fn selectLine(gpa: Allocator, raw: []const u8, id: u16, buf: []u8) ![]const u8 {
    const p = try std.json.parseFromSlice(Status, gpa, raw, .{ .ignore_unknown_fields = true });
    defer p.deinit();
    for (p.value.tabs, 1..) |t, place| {
        if (t.id == id) return std.fmt.bufPrint(buf, "tab.select {d}\n", .{place}) catch unreachable;
    }
    return error.Refused;
}
