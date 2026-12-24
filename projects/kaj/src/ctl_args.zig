//! The argv that `tab.new` and `window.new` carry over the ctl socket's one-line requests.
//!
//! Tokens are separated by blanks, and a token that holds one spells it with an escape
//! (`\s` space, `\t`, `\n`, `\r`, `\\`; `\0` alone is the empty token). A token without
//! blanks or backslashes is written as itself, so plain text typed at the socket still works.
const std = @import("std");

pub const tokens_max = 128;
pub const env_max = 64;
/// Well inside the 512-byte Wayland request the class travels in.
pub const class_max = 128;

const verbs = [_][]const u8{ "tab.new", "window.new" };

/// Whether the daemon reads this command's arguments as escaped tokens.
pub fn framed(verb: []const u8) bool {
    for (verbs) |v| if (std.mem.eql(u8, verb, v)) return true;
    return false;
}

/// What follows `verb` when `line` is that command.
pub fn after(line: []const u8, verb: []const u8) ?[]const u8 {
    if (!std.mem.startsWith(u8, line, verb)) return null;
    const rest = line[verb.len..];
    if (rest.len > 0 and rest[0] != ' ' and rest[0] != '\t') return null;
    return rest;
}

pub fn encode(args: anytype, out: []u8) error{TooLong}![]const u8 {
    var n: usize = 0;
    for (args, 0..) |a, i| {
        if (i > 0) try put(out, &n, " ");
        if (a.len == 0) try put(out, &n, "\\0");
        for (a) |c| try put(out, &n, switch (c) {
            ' ' => "\\s",
            '\t' => "\\t",
            '\n' => "\\n",
            '\r' => "\\r",
            '\\' => "\\\\",
            else => &.{c},
        });
    }
    return out[0..n];
}

fn put(out: []u8, n: *usize, s: []const u8) error{TooLong}!void {
    if (out.len - n.* < s.len) return error.TooLong;
    @memcpy(out[n.*..][0..s.len], s);
    n.* += s.len;
}

pub const DecodeError = error{ BadEscape, TooManyArgs };

/// The tokens of `line`, unescaped into `store`, which must be as long as `line`.
pub fn decode(line: []const u8, store: []u8, out: *[tokens_max][]const u8) DecodeError![]const []const u8 {
    std.debug.assert(store.len >= line.len);
    var n: usize = 0;
    var used: usize = 0;
    var it = std.mem.tokenizeAny(u8, line, " \t");
    while (it.next()) |tok| {
        if (n == out.len) return error.TooManyArgs;
        const start = used;
        var i: usize = 0;
        while (i < tok.len) : (i += 1) {
            var c = tok[i];
            if (c == '\\') {
                i += 1;
                if (i == tok.len) return error.BadEscape;
                c = switch (tok[i]) {
                    's' => ' ',
                    't' => '\t',
                    'n' => '\n',
                    'r' => '\r',
                    '\\' => '\\',
                    '0' => if (tok.len == 2) continue else return error.BadEscape,
                    else => return error.BadEscape,
                };
            }
            store[used] = c;
            used += 1;
        }
        out[n] = store[start..used];
        n += 1;
    }
    return out[0..n];
}

pub const Launch = struct {
    class: []const u8 = "",
    title: []const u8 = "",
    wait: bool = false,
    env_buf: [env_max][]const u8 = undefined,
    env_n: usize = 0,
    /// Empty: the default shell.
    argv: []const []const u8 = &.{},

    pub fn env(self: *const Launch) []const []const u8 {
        return self.env_buf[0..self.env_n];
    }
};

pub const LaunchError = error{ UnknownOption, MissingValue, BadEnv, ReservedEnv, TooManyEnv, ClassTooLong, MissingCmd };

/// The pane's own link to Kaj: a value from the caller would break its native bridge.
const reserved_env = [_][]const u8{ "KAJ_PANE", "KAJ_NATIVE_FD", "OSC7577_TOKEN" };

pub fn envKey(pair: []const u8) []const u8 {
    return pair[0 .. std.mem.indexOfScalar(u8, pair, '=') orelse pair.len];
}

pub const Kind = enum { tab, window };

pub fn parseLaunch(kind: Kind, tokens: []const []const u8) LaunchError!Launch {
    var l: Launch = .{};
    var i: usize = 0;
    while (i < tokens.len and std.mem.startsWith(u8, tokens[i], "--")) : (i += 1) {
        const opt = tokens[i];
        if (opt.len == 2) {
            i += 1;
            break;
        }
        if (kind == .window and std.mem.eql(u8, opt, "--wait")) {
            l.wait = true;
            continue;
        }
        const is_env = std.mem.eql(u8, opt, "--env");
        const is_class = kind == .window and std.mem.eql(u8, opt, "--class");
        const is_title = kind == .window and std.mem.eql(u8, opt, "--title");
        if (!is_env and !is_class and !is_title) return error.UnknownOption;
        i += 1;
        if (i == tokens.len) return error.MissingValue;
        const v = tokens[i];
        if (is_class) {
            if (v.len > class_max) return error.ClassTooLong;
            l.class = v;
        } else if (is_title) {
            l.title = v;
        } else {
            const key = envKey(v);
            if (key.len == 0 or key.len == v.len) return error.BadEnv;
            for (reserved_env) |r| if (std.mem.eql(u8, key, r)) return error.ReservedEnv;
            if (l.env_n == env_max) return error.TooManyEnv;
            l.env_buf[l.env_n] = v;
            l.env_n += 1;
        }
    }
    l.argv = tokens[i..];
    if (l.argv.len > 0 and l.argv[0].len == 0) return error.MissingCmd;
    if (kind == .window and l.argv.len == 0) return error.MissingCmd;
    return l;
}

pub fn errorReply(e: (DecodeError || LaunchError)) []const u8 {
    return switch (e) {
        inline else => |known| comptime blk: {
            var name: []const u8 = "";
            for (@errorName(known), 0..) |c, i| {
                if (std.ascii.isUpper(c) and i > 0) name = name ++ "-";
                name = name ++ &[_]u8{std.ascii.toLower(c)};
            }
            break :blk "{\"ok\":false,\"error\":\"" ++ name ++ "\"}\n";
        },
    };
}
