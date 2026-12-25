const std = @import("std");
const value = @import("value.zig");
const heap = @import("heap.zig");
const str = @import("str.zig");
const classes = @import("classes.zig");
const Value = value.Value;

pub const Error = error{Thrown};

pub var thrown: Value = .nil;

pub var oom_exception: Value = .nil;

pub fn outOfMemory() Error {
    thrown = oom_exception;
    return error.Thrown;
}

pub fn throwValue(v: Value) Error {
    thrown = v;
    return error.Thrown;
}

pub fn make(cls: classes.Id, msg: Value, data: Value, cause: Value) Error!Value {
    const trace = if (cls != .OutOfMemoryError) (@import("eval.zig").captureTrace() catch .nil) else .nil;
    const e = try heap.alloc(value.Exception, 0);
    e.class = classes.get(cls);
    e.msg = msg;
    e.data = data;
    e.cause = cause;
    e.trace = trace;
    return Value.fromObj(e);
}

pub noinline fn throwf(cls: classes.Id, comptime fmt: []const u8, args: anytype) Error {
    @branchHint(.cold);
    if (fmt.len == 0) {
        thrown = make(cls, .nil, .nil, .nil) catch |e| return e;
        return error.Thrown;
    }
    var buf: [2048]u8 = undefined;
    const msg = std.fmt.bufPrint(&buf, fmt, args) catch buf[0..];
    const s = str.fromBytes(msg) catch |e| return e;
    thrown = make(cls, s, .nil, .nil) catch |e| return e;
    return error.Thrown;
}

pub noinline fn exInfo(comptime fmt: []const u8, args: anytype, data: Value) Error {
    @branchHint(.cold);
    var buf: [2048]u8 = undefined;
    const msg = std.fmt.bufPrint(&buf, fmt, args) catch buf[0..];
    const s = str.fromBytes(msg) catch |e| return e;
    const d = if (data == .nil) (@import("coll.zig").emptyMap()) else data;
    thrown = make(.ExceptionInfo, s, d, .nil) catch |e| return e;
    return error.Thrown;
}

pub fn init() !void {
    const e = try heap.alloc(value.Exception, 0);
    e.class = classes.get(.OutOfMemoryError);
    e.msg = try str.fromBytes("Java heap space");
    e.data = .nil;
    e.cause = .nil;
    e.trace = .nil;
    oom_exception = Value.fromObj(e);
}
