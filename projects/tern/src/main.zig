const std = @import("std");
const sys = @import("sys");
const snabb = @import("snabb");
const api = snabb.api;
const headless = @import("headless.zig");
const natives = @import("natives.zig");
const lisp = @import("lisp/lisp.zig");

pub const tern_init = init;

const libs = [_]snabb.Lib{
    .{ .name = "tern.core", .src = @embedFile("clj/tern/core.clj") },
    .{ .name = "tern.api", .src = @embedFile("clj/tern/api.clj") },
    .{ .name = "tern.reload", .src = @embedFile("clj/tern/reload.clj") },
    .{ .name = "tern.resume", .src = @embedFile("clj/tern/resume.clj") },
    .{ .name = "tern.control", .src = @embedFile("clj/tern/control.clj") },
    .{ .name = "tern.pair.owner", .src = @embedFile("clj/tern/pair/owner.clj") },
    .{ .name = "tern.pair", .src = @embedFile("clj/tern/pair.clj") },
    .{ .name = "tern.main", .src = @embedFile("clj/tern/main.clj") },
    .{ .name = "tern.lscolors", .src = @embedFile("clj/tern/lscolors.clj") },
    .{ .name = "tern.filecolor", .src = @embedFile("clj/tern/filecolor.clj") },
    .{ .name = "tern.default", .src = @embedFile("clj/tern/default.clj") },
    .{ .name = "tern.mod.lisp", .src = @embedFile("clj/tern/mod/lisp.clj") },
    .{ .name = "tern.mod.org", .src = @embedFile("clj/tern/mod/org.clj") },
    .{ .name = "tern.mod.jj", .src = @embedFile("clj/tern/mod/jj.clj") },
    .{ .name = "tern.mod.lsp", .src = @embedFile("clj/tern/mod/lsp.clj") },
    .{ .name = "tern.mod.rex", .src = @embedFile("clj/tern/mod/rex.clj") },
    .{ .name = "tern.tree.plan", .src = @embedFile("clj/tern/tree/plan.clj") },
    .{ .name = "tern.tree.fs", .src = @embedFile("clj/tern/tree/fs.clj") },
    .{ .name = "tern.mod.tree", .src = @embedFile("clj/tern/mod/tree.clj") },
    .{ .name = "tern.doc", .src = @embedFile("clj/tern/doc.clj") },
    .{ .name = "tern.design", .src = @embedFile("clj/tern/design.clj") },
    .{ .name = "tern.varv.md", .src = @embedFile("clj/tern/varv/md.clj") },
    .{ .name = "tern.varv.view", .src = @embedFile("clj/tern/varv/view.clj") },
    .{ .name = "tern.mod.varv", .src = @embedFile("clj/tern/mod/varv.clj") },
    .{ .name = "tern.mod.notify", .src = @embedFile("clj/tern/mod/notify.clj") },
    .{ .name = "tern.utkik.client", .src = @embedFile("clj/tern/utkik/client.clj") },
    .{ .name = "tern.utkik.agy", .src = @embedFile("clj/tern/utkik/agy.clj") },
    .{ .name = "tern.utkik.view", .src = @embedFile("clj/tern/utkik/view.clj") },
    .{ .name = "tern.mod.utkik", .src = @embedFile("clj/tern/mod/utkik.clj") },
};

fn init() anyerror!void {
    try natives.define();
    _ = try eval(libs[0].src);
    _ = try eval("(require 'tern.api 'tern.reload 'tern.resume 'tern.control 'tern.pair 'tern.main 'tern.default 'tern.design 'tern.mod.lisp 'tern.mod.org 'tern.mod.jj 'tern.mod.lsp 'tern.mod.rex 'tern.tree.plan 'tern.tree.fs 'tern.mod.tree 'tern.varv.view 'tern.mod.varv 'tern.mod.notify 'tern.utkik.client 'tern.utkik.view 'tern.mod.utkik)");
}

fn eval(src: []const u8) !api.value.Value {
    return api.rt.loadString(src, .nil);
}

fn setupEditor() !void {
    const ed = &natives.ed;
    ed.* = .{};
    try ed.init();
    ed.opts.clipboard = true;
    ed.opts.glass = true;
    natives.vim = .{ .ed = ed };
    lisp.install(&natives.vim);
}

fn entry(args: []const [:0]const u8) anyerror!void {
    if (args.len >= 1 and std.mem.eql(u8, args[0], "--batch")) {
        return headless.batch(if (args.len >= 2) args[1] else "");
    }
    if (args.len >= 2 and std.mem.eql(u8, args[0], "--attach")) {
        std.process.exit(@import("ui/pair.zig").attachMain(args[1]));
    }
    try setupEditor();
    if (args.len >= 2 and std.mem.eql(u8, args[0], "--eval")) {
        const v = eval(args[1]) catch |e| {
            std.debug.print("tern --eval: {s}\n", .{@errorName(e)});
            return e;
        };
        _ = v;
        return;
    }
    var vs: [256]api.value.Value = undefined;
    var n: usize = 0;
    for (args) |a| {
        if (n >= vs.len) break;
        vs[n] = try api.str.fromBytes(a);
        n += 1;
    }
    const files = try api.coll.vectorFrom(vs[0..n]);
    _ = try eval("(require 'tern.main)");
    const run = try eval("tern.main/main");
    _ = api.eval.call(run, &.{files}) catch |e| {
        @import("ui/term.zig").leave();
        std.debug.print("tern: {s}\n", .{@errorName(e)});
        return e;
    };
}

pub fn main(init_: std.process.Init.Minimal) !void {
    sys.setEnviron(init_.environ);
    if (sys.getenv("TERN_AS_FBB") != null) return snabb.main(init_);
    snabb.embed = .{ .init = init, .main = entry, .libs = &libs };
    return snabb.main(init_);
}
