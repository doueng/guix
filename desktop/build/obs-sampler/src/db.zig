const std = @import("std");

pub const Handle = opaque {};
pub const Stmt = opaque {};
extern fn sqlite3_open_v2(name: [*:0]const u8, db: *?*Handle, flags: c_int, vfs: ?[*:0]const u8) c_int;
extern fn sqlite3_close_v2(db: *Handle) c_int;
extern fn sqlite3_exec(db: *Handle, sql: [*:0]const u8, cb: ?*const anyopaque, arg: ?*anyopaque, err: ?*?[*:0]u8) c_int;
extern fn sqlite3_prepare_v2(db: *Handle, sql: [*]const u8, n: c_int, stmt: *?*Stmt, tail: ?*?[*]const u8) c_int;
extern fn sqlite3_bind_int64(s: *Stmt, i: c_int, v: i64) c_int;
extern fn sqlite3_bind_double(s: *Stmt, i: c_int, v: f64) c_int;
extern fn sqlite3_bind_text(s: *Stmt, i: c_int, v: [*]const u8, n: c_int, destructor: isize) c_int;
extern fn sqlite3_bind_null(s: *Stmt, i: c_int) c_int;
extern fn sqlite3_step(s: *Stmt) c_int;
extern fn sqlite3_reset(s: *Stmt) c_int;
extern fn sqlite3_clear_bindings(s: *Stmt) c_int;
extern fn sqlite3_finalize(s: *Stmt) c_int;
extern fn sqlite3_column_text(s: *Stmt, i: c_int) ?[*:0]const u8;
extern fn sqlite3_errmsg(db: *Handle) [*:0]const u8;
extern fn sqlite3_busy_timeout(db: *Handle, ms: c_int) c_int;

const ROW = 100;
const DONE = 101;
const OPEN_READWRITE = 0x2;
const OPEN_CREATE = 0x4;
const TRANSIENT: isize = -1;

pub const Value = union(enum) { null, int: i64, real: f64, text: []const u8 };

pub const Db = struct {
    h: *Handle,
    host_stmt: ?*Stmt = null,
    proc_stmt: ?*Stmt = null,
    cmd_stmt: ?*Stmt = null,

    pub fn open(path: [*:0]const u8) !Db {
        var h: ?*Handle = null;
        if (sqlite3_open_v2(path, &h, OPEN_READWRITE | OPEN_CREATE, null) != 0) return error.Open;
        var db = Db{ .h = h.? };
        _ = sqlite3_busy_timeout(db.h, 5000);
        for (schema) |s| try db.exec(s);
        try db.addPressureColumns();
        db.host_stmt = try db.prepare(host_insert);
        db.proc_stmt = try db.prepare(proc_insert);
        db.cmd_stmt = try db.prepare(cmd_insert);
        return db;
    }

    pub fn close(db: Db) void {
        if (db.host_stmt) |s| _ = sqlite3_finalize(s);
        if (db.proc_stmt) |s| _ = sqlite3_finalize(s);
        if (db.cmd_stmt) |s| _ = sqlite3_finalize(s);
        _ = sqlite3_close_v2(db.h);
    }

    fn prepare(db: Db, sql: []const u8) !*Stmt {
        var s: ?*Stmt = null;
        if (sqlite3_prepare_v2(db.h, sql.ptr, @intCast(sql.len), &s, null) != 0) {
            std.debug.print("obs-sampler: sqlite: {s}\n", .{sqlite3_errmsg(db.h)});
            return error.Sql;
        }
        return s.?;
    }

    pub fn exec(db: Db, sql: [*:0]const u8) !void {
        if (sqlite3_exec(db.h, sql, null, null, null) != 0) {
            std.debug.print("obs-sampler: sqlite: {s}\n", .{sqlite3_errmsg(db.h)});
            return error.Sql;
        }
    }

    pub fn runStmt(db: Db, s: *Stmt, values: []const Value) !void {
        _ = sqlite3_reset(s);
        _ = sqlite3_clear_bindings(s);
        for (values, 1..) |v, i| _ = switch (v) {
            .null => sqlite3_bind_null(s, @intCast(i)),
            .int => |n| sqlite3_bind_int64(s, @intCast(i), n),
            .real => |r| sqlite3_bind_double(s, @intCast(i), r),
            .text => |t| sqlite3_bind_text(s, @intCast(i), t.ptr, @intCast(t.len), TRANSIENT),
        };
        var rc = sqlite3_step(s);
        while (rc == ROW) rc = sqlite3_step(s);
        if (rc != DONE) {
            std.debug.print("obs-sampler: sqlite: {s}\n", .{sqlite3_errmsg(db.h)});
            return error.Sql;
        }
    }

    pub fn run(db: Db, sql: []const u8, values: []const Value) !void {
        const s = try db.prepare(sql);
        defer _ = sqlite3_finalize(s);
        try db.runStmt(s, values);
    }

    fn addPressureColumns(db: Db) !void {
        var s: ?*Stmt = null;
        const q = "pragma table_info(host)";
        if (sqlite3_prepare_v2(db.h, q, q.len, &s, null) != 0) return error.Sql;
        var have: [pressure_cols.len]bool = @splat(false);
        while (sqlite3_step(s.?) == ROW) {
            const name = std.mem.span(sqlite3_column_text(s.?, 1) orelse continue);
            for (pressure_cols, 0..) |c, i| if (std.mem.eql(u8, c, name)) {
                have[i] = true;
            };
        }
        _ = sqlite3_finalize(s.?);
        for (pressure_cols, 0..) |c, i| if (!have[i]) {
            var buf: [96]u8 = undefined;
            try db.exec(try std.fmt.bufPrintSentinel(&buf, "alter table host add column {s} integer", .{c}, 0));
        };
    }
};

pub const schema = [_][*:0]const u8{
    "pragma journal_mode=wal",
    "pragma synchronous=normal",
    "pragma mmap_size=67108864",
    "pragma cache_size=-8000",
    "pragma temp_store=memory",
    "create table if not exists host (at integer primary key, mem_total_kb integer, mem_avail_kb integer, swap_used_kb integer, cpu_pct real, load1 real, bat_pct integer, bat_status text, power_mw integer, heatpipe_mw integer, temp_max_c real, collector_ms integer, collector_rss_kb integer)",
    "create table if not exists proc (at integer not null, pid integer not null, start integer, label text not null, grp text not null, rss_kb integer, pss_kb integer, swap_kb integer, cpu_ms integer)",
    "create index if not exists proc_at on proc (at)",
    "create index if not exists proc_label on proc (label, at)",
    "create table if not exists cmd (pid integer not null, start integer not null, at integer not null, label text not null, argv text not null, primary key (pid, start))",
    "create index if not exists cmd_label on cmd (label, at)",
};

pub const pressure_cols = [_][]const u8{ "swap_in_kb", "swap_out_kb", "majflt", "allocstall", "scan_direct", "refault", "oom_kill", "psi_some_ms", "psi_full_ms", "zram_orig_kb", "zram_used_kb" };

pub const host_cols = [_][]const u8{ "at", "mem_total_kb", "mem_avail_kb", "swap_used_kb", "cpu_pct", "load1", "bat_pct", "bat_status", "power_mw", "heatpipe_mw", "temp_max_c", "collector_ms", "collector_rss_kb" } ++ pressure_cols;

pub const host_insert = blk: {
    var s: []const u8 = "insert or replace into host (";
    for (host_cols, 0..) |c, i| s = s ++ (if (i > 0) "," else "") ++ c;
    s = s ++ ") values (";
    for (host_cols, 0..) |_, i| s = s ++ (if (i > 0) ",?" else "?");
    break :blk s ++ ")";
};

pub const proc_insert = "insert or replace into proc (at,pid,start,label,grp,rss_kb,pss_kb,swap_kb,cpu_ms) values (?,?,?,?,?,?,?,?,?)";
pub const cmd_insert = "insert or ignore into cmd (pid, start, at, label, argv) values (?, ?, ?, ?, ?)";

const hour_ms: i64 = 3600000;
const day_ms: i64 = 86400000;

pub fn prune(db: Db, now_ms: i64) !void {
    const cut = hour_ms * @divFloor(now_ms - 2 * day_ms, hour_ms);
    try db.exec("begin");
    errdefer db.exec("rollback") catch {};
    try db.run(
        \\insert into proc (at, pid, start, label, grp, rss_kb, pss_kb, swap_kb, cpu_ms)
        \\select (at / ?) * ?, -1, max(n), label, grp, max(rss), max(pss), max(swap), sum(cpu)
        \\from (select at, label, grp, count(*) n, sum(rss_kb) rss, sum(coalesce(pss_kb, rss_kb)) pss,
        \\             sum(swap_kb) swap, sum(cpu_ms) cpu
        \\      from proc where at < ? and pid >= 0 group by at, label)
        \\group by at / ?, label
    , &.{ .{ .int = hour_ms }, .{ .int = hour_ms }, .{ .int = cut }, .{ .int = hour_ms } });
    try db.run("delete from proc where at < ? and pid >= 0", &.{.{ .int = cut }});
    try db.exec("commit");
    try db.run("delete from proc where at < ?", &.{.{ .int = now_ms - 14 * day_ms }});
    try db.run("delete from host where at < ?", &.{.{ .int = now_ms - 90 * day_ms }});
    try db.run("delete from cmd where at < ?", &.{.{ .int = now_ms - 14 * day_ms }});
}
