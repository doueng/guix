//! The name a process is known by, and its command line scrubbed of secrets:
//! the rules desktop/lib/obs/proc.clj had (T243, T453), now the sampler's alone.
const std = @import("std");
const mem = std.mem;

pub const argv_max = 120;
pub const args_max = 256;

/// The name after the last /, without a store hash, a leading dot, -real or
/// -VERSION.
pub fn base(s: []const u8) []const u8 {
    var b = s[if (mem.lastIndexOfScalar(u8, s, '/')) |i| i + 1 else 0..];
    if (b.len > 33 and b[32] == '-') {
        const hashed = for (b[0..32]) |c| {
            if (!(std.ascii.isDigit(c) or std.ascii.isLower(c))) break false;
        } else true;
        if (hashed) b = b[33..];
    }
    if (b.len > 0 and b[0] == '.') b = b[1..];
    if (mem.endsWith(u8, b, "-real")) b = b[0 .. b.len - 5];
    // -[0-9][0-9.]* at the end
    var i = b.len;
    while (i > 0 and (std.ascii.isDigit(b[i - 1]) or b[i - 1] == '.')) i -= 1;
    if (i > 0 and i < b.len and b[i - 1] == '-' and std.ascii.isDigit(b[i])) b = b[0 .. i - 1];
    return b;
}

fn argAfter(argv: []const []const u8, flag: []const u8) ?[]const u8 {
    for (argv, 0..) |a, i| if (mem.eql(u8, a, flag)) return if (i + 1 < argv.len) argv[i + 1] else null;
    return null;
}

fn flagValue(argv: []const []const u8, prefix: []const u8) ?[]const u8 {
    for (argv) |a| if (mem.startsWith(u8, a, prefix)) return a[prefix.len..];
    return null;
}

fn firstPlain(argv: []const []const u8) ?[]const u8 {
    for (argv) |a| if (!mem.startsWith(u8, a, "-")) return a;
    return null;
}

/// guix itself: bin/guix, run by guile.
fn guixBin(s: []const u8) bool {
    return mem.eql(u8, s, "bin/guix") or mem.endsWith(u8, s, "/bin/guix");
}

const Out = struct {
    buf: []u8,
    len: usize = 0,
    fn add(o: *Out, s: []const u8) void {
        const n = @min(s.len, o.buf.len - o.len);
        @memcpy(o.buf[o.len..][0..n], s[0..n]);
        o.len += n;
    }
    fn words(o: *Out, ws: []const ?[]const u8) []const u8 {
        var first = true;
        for (ws) |w| if (w) |s| {
            if (!first) o.add(" ");
            o.add(s);
            first = false;
        };
        return o.buf[0..o.len];
    }
};

fn bbLabel(o: *Out, prog: []const u8, args: []const []const u8) []const u8 {
    const config = argAfter(args, "--config");
    const main = argAfter(args, "-m");
    if (main) |m| if (mem.eql(u8, m, "varv.main")) {
        var i: usize = 0;
        while (!mem.eql(u8, args[i], m)) i += 1;
        const after = args[i + 1 ..];
        if (after.len == 0) return o.words(&.{"varv"});
        const more = after[1..];
        var who: ?[]const u8 = firstPlain(more);
        if (argAfter(more, "--id")) |id| who = if (mem.startsWith(u8, id, "super-")) id[6..] else id;
        return o.words(&.{ "varv", after[0], who });
    };
    if (main) |m| if (mem.eql(u8, m, "varv.mcp")) return o.words(&.{"varv mcp"});
    if (config) |c| if (mem.indexOf(u8, c, "/varv/") != null) {
        for (args) |a| if (mem.indexOf(u8, a, "nrepl.server") != null) return o.words(&.{"varv sandbox"});
    };
    if (config) |c| if (mem.indexOf(u8, c, "brygga") != null) {
        var i: usize = 0;
        while (!mem.eql(u8, args[i], c)) i += 1;
        o.add("brygga ");
        o.add(firstPlain(args[i + 1 ..]) orelse "");
        return o.buf[0..o.len];
    };
    if (main) |m| return o.words(&.{ prog, m });
    for (args) |a| {
        if (mem.startsWith(u8, a, "-")) continue;
        if (config != null and mem.eql(u8, a, config.?)) continue;
        if (main != null and mem.eql(u8, a, main.?)) continue;
        if (mem.startsWith(u8, a, "(")) break;
        return o.words(&.{ prog, base(a) });
    }
    return o.words(&.{prog});
}

/// A short, stable name for the process ARGV runs: `varv acp W330`, `chrome
/// renderer`, `emacs varv-super`; [COMM] for a kernel thread.
pub fn label(buf: []u8, argv_in: []const []const u8, comm: []const u8) []const u8 {
    var o = Out{ .buf = buf };
    var split: [args_max][]const u8 = undefined;
    var argv = argv_in;
    // Chrome's children rewrite argv into one space-joined string.
    if (argv.len == 1 and mem.indexOfScalar(u8, argv[0], ' ') != null) {
        var n: usize = 0;
        var it = mem.splitScalar(u8, argv[0], ' ');
        while (it.next()) |w| : (n += 1) {
            if (n == split.len) break;
            split[n] = w;
        }
        argv = split[0..n];
    }
    // Guix runs some programs through ld.so with --argv0.
    var wrapped: [args_max][]const u8 = undefined;
    if (argv.len > 0 and mem.indexOf(u8, argv[0], "ld-linux") != null) if (argAfter(argv, "--argv0")) |a0| {
        wrapped[0] = a0;
        const rest = if (argv.len > 3) argv[3..] else argv[argv.len..];
        const n = @min(rest.len, wrapped.len - 1);
        @memcpy(wrapped[1..][0..n], rest[0..n]);
        argv = wrapped[0 .. n + 1];
    };
    if (argv.len == 0) {
        o.add("[");
        o.add(comm);
        o.add("]");
        return o.buf[0..o.len];
    }
    const prog = base(argv[0]);
    const args = argv[1..];
    if (mem.eql(u8, prog, "snabb") or mem.eql(u8, prog, "bb")) return bbLabel(&o, prog, args);
    if (mem.startsWith(u8, prog, "chrome") or mem.startsWith(u8, prog, "chromium")) {
        const t = flagValue(args, "--type=");
        const kind = if (t == null) "browser" else if (mem.eql(u8, t.?, "zygote")) "renderer" else if (mem.endsWith(u8, t.?, "-process")) t.?[0 .. t.?.len - 8] else t.?;
        return o.words(&.{ "chrome", kind });
    }
    if (mem.eql(u8, prog, "emacs")) {
        var daemon = false;
        for (args) |a| if (mem.startsWith(u8, a, "--daemon")) {
            daemon = true;
        };
        const kind = flagValue(args, "--fg-daemon=") orelse flagValue(args, "--bg-daemon=") orelse if (daemon) "daemon" else "frame";
        return o.words(&.{ "emacs", kind });
    }
    if (mem.eql(u8, prog, "node") or mem.eql(u8, prog, "python3") or mem.eql(u8, prog, "python") or mem.eql(u8, prog, "guile")) {
        // guix's commands run as guile on bin/guix; the daemon's offload hook
        // passes a lone \ before it. The subcommand tells a 12 GB `guix home`
        // evaluation from an idle `guix offload` (T453).
        if (mem.eql(u8, prog, "guile")) for (args, 0..) |a, i| if (guixBin(a)) {
            return o.words(&.{ "guix", firstPlain(args[i + 1 ..]) });
        };
        const script: ?[]const u8 = for (args) |a| {
            if (!mem.startsWith(u8, a, "-") and !mem.eql(u8, a, "\\")) break a;
        } else null;
        if (script) |s| if (mem.eql(u8, prog, "guile") and mem.eql(u8, base(s), "shepherd")) return o.words(&.{"shepherd"});
        if (script) |s| {
            if (mem.indexOf(u8, s, "claude") != null) return o.words(&.{"claude-code"});
            return o.words(&.{ prog, base(s) });
        }
        return o.words(&.{prog});
    }
    if (mem.eql(u8, prog, "claude")) return o.words(&.{"claude-code"});
    if (mem.eql(u8, prog, "java")) {
        const jar = if (argAfter(args, "-jar")) |j| base(j) else if (args.len > 0) args[args.len - 1] else null;
        return o.words(&.{ "java", jar });
    }
    return o.words(&.{prog});
}

/// The first word of a label: varv, chrome, emacs.
pub fn group(l: []const u8) []const u8 {
    return l[0 .. mem.indexOfScalar(u8, l, ' ') orelse l.len];
}

// ---------------------------------------------------------------- scrub

fn isWord(c: u8) bool {
    return std.ascii.isAlphanumeric(c) or c == '_';
}

const secret_flags = [_][]const u8{ "token", "password", "passwd", "secret", "apikey", "api-key", "api_key", "cookie", "credential", "privatekey", "private-key", "private_key" };
const secret_names = [_][]const u8{ "token", "secret", "password", "passwd", "apikey", "api-key", "api_key" };

fn endsWithAnyIgnoreCase(s: []const u8, words: []const []const u8) bool {
    for (words) |w| {
        if (std.ascii.endsWithIgnoreCase(s, w)) return true;
        if (s.len > 0 and (s[s.len - 1] == 's' or s[s.len - 1] == 'S') and std.ascii.endsWithIgnoreCase(s[0 .. s.len - 1], w)) return true;
    }
    return false;
}

/// Whether FLAG (a word starting with -, up to any =) names a secret: it ends
/// in token, password, secret, api-key, cookie, credential or private-key
/// (an s allowed), or holds auth followed by word characters only.
fn secretFlag(flag: []const u8) bool {
    if (flag.len < 2 or flag[0] != '-') return false;
    if (endsWithAnyIgnoreCase(flag, &secret_flags)) return true;
    if (std.ascii.findIgnoreCase(flag, "auth")) |i| {
        for (flag[i + 4 ..]) |c| if (!isWord(c)) return false;
        return true;
    }
    return false;
}

fn containsAnyIgnoreCase(s: []const u8, words: []const []const u8) bool {
    for (words) |w| if (std.ascii.findIgnoreCase(s, w) != null) return true;
    return false;
}

fn tokenShape(w: []const u8) bool {
    const Shape = struct { prefix: []const u8, min: usize };
    const shapes = [_]Shape{ .{ .prefix = "sk-", .min = 8 }, .{ .prefix = "github_pat_", .min = 8 }, .{ .prefix = "tskey-", .min = 8 }, .{ .prefix = "AKIA", .min = 12 } };
    for (shapes) |s| if (mem.startsWith(u8, w, s.prefix) and w.len >= s.prefix.len + s.min) return true;
    if (w.len >= 12 and w[0] == 'g' and w[1] == 'h' and mem.indexOfScalar(u8, "pousr", w[2]) != null and w[3] == '_') return true;
    if (w.len >= 13 and mem.startsWith(u8, w, "xox") and mem.indexOfScalar(u8, "abpr", w[3]) != null and w[4] == '-') return true;
    return false;
}

fn opaqueRun(w: []const u8) bool {
    var run: usize = 0;
    for (w) |c| {
        if (std.ascii.isAlphanumeric(c) or c == '+' or c == '_' or c == '=') {
            run += 1;
            if (run >= 40) return true;
        } else run = 0;
    }
    return false;
}

/// ARGV as one line of at most argv_max characters, with what looks like a
/// secret replaced by ***.
pub fn scrub(buf: *[argv_max * 2]u8, argv: []const []const u8) []const u8 {
    var o = Out{ .buf = buf };
    var mask_next = false;
    for (argv, 0..) |arg_raw, ai| {
        if (ai > 0) o.add(" ");
        // Words of the argument, as the line would split them.
        var it = mem.tokenizeAny(u8, arg_raw, " \n\r\t");
        var first_word = true;
        while (it.next()) |w| {
            if (!first_word) o.add(" ");
            first_word = false;
            if (mask_next) {
                o.add("***");
                mask_next = false;
                continue;
            }
            if (std.ascii.eqlIgnoreCase(w, "bearer")) {
                o.add(w);
                mask_next = true;
                continue;
            }
            const eq = mem.indexOfScalar(u8, w, '=');
            const flag = w[0 .. eq orelse w.len];
            if (secretFlag(flag)) {
                o.add(flag);
                if (eq) |_| o.add("=***") else mask_next = true;
                continue;
            }
            if (eq) |e| {
                var s = e;
                while (s > 0 and isWord(w[s - 1])) s -= 1;
                if (containsAnyIgnoreCase(w[s..e], &secret_names)) {
                    o.add(w[0 .. e + 1]);
                    o.add("***");
                    continue;
                }
            }
            if (tokenShape(w) or opaqueRun(w)) {
                o.add("***");
                continue;
            }
            if (mem.indexOf(u8, w, "://")) |p| if (mem.indexOfScalar(u8, w[p + 3 ..], '@')) |at_rel| {
                const cred = w[p + 3 ..][0..at_rel];
                if (mem.indexOfScalar(u8, cred, ':') != null and mem.indexOfScalar(u8, cred, '/') == null) {
                    o.add(w[0 .. p + 3]);
                    o.add("***");
                    o.add(w[p + 3 + at_rel ..]);
                    continue;
                }
            };
            o.add(w);
        }
    }
    const line = o.buf[0..o.len];
    if (std.unicode.utf8CountCodepoints(line) catch line.len <= argv_max) return line;
    // Cut to argv_max - 1 characters and an ellipsis.
    var cps: usize = 0;
    var i: usize = 0;
    while (i < line.len and cps < argv_max - 1) : (cps += 1) i += std.unicode.utf8ByteSequenceLength(line[i]) catch 1;
    const ell = "\u{2026}";
    @memcpy(buf[i..][0..ell.len], ell);
    return buf[0 .. i + ell.len];
}

test "labels" {
    const t = std.testing;
    var b: [256]u8 = undefined;
    const cases = .{
        .{ "varv acp W330", &[_][]const u8{ "snabb", "--config", "/g/projects/varv/bin/../bb.edn", "-m", "varv.main", "acp", "--id", "super-W330" }, "snabb" },
        .{ "varv sandbox", &[_][]const u8{ "snabb", "--config", "/g/projects/varv/bb.edn", "-e", "(require '[babashka.nrepl.server :as srv])" }, "snabb" },
        .{ "varv mcp", &[_][]const u8{ "snabb", "--config", "/g/projects/varv/bb.edn", "-m", "varv.mcp" }, "snabb" },
        .{ "varv super serve", &[_][]const u8{ "snabb", "--config", "/g/varv/bb.edn", "-m", "varv.main", "super", "serve" }, "snabb" },
        .{ "chrome renderer", &[_][]const u8{"/app/extra/chrome --type=zygote --no-zygote-sandbox"}, "chrome" },
        .{ "chrome gpu", &[_][]const u8{ "/app/extra/chrome", "--type=gpu-process" }, "chrome" },
        .{ "claude-code", &[_][]const u8{ "/p/lib/ld-linux-aarch64.so.1", "--argv0", "/n/@anthropic-ai/claude-agent-sdk-linux-arm64/claude", "/n/claude", "-p" }, "ld-linux" },
        .{ "emacs varv-super", &[_][]const u8{ "/p/bin/.emacs-31.1-real", "--fg-daemon=varv-super" }, "emacs" },
        .{ "[kworker/0]", &[_][]const u8{}, "kworker/0" },
        .{ "snabb stale", &[_][]const u8{ "snabb", "/home/me/.local/bin/stale", "--all" }, "snabb" },
        // guix by subcommand, the Shepherd by its script, store scripts without their hash (T453).
        .{ "guix home", &[_][]const u8{ "/gnu/store/x-guile-wrapper/bin/guile", "--no-auto-compile", "/home/me/.config/guix/current/bin/guix", "home", "build", "-L", "/r/modules", "/r/shepherd.scm" }, "guix" },
        .{ "guix offload", &[_][]const u8{ "/gnu/store/x-guix-1.5.0/libexec/guix/guile", "\\", "/gnu/store/x-guix-1.5.0/bin/guix", "offload", "aarch64-linux" }, "guile" },
        .{ "guix", &[_][]const u8{ "guile", "/c/bin/guix" }, "guile" },
        .{ "shepherd", &[_][]const u8{ "/gnu/store/x-guile-3.0.9/bin/guile", "--no-auto-compile", "/gnu/store/ida34syikaz7ad415067pwylkf18l7d2-shepherd-1.0.9/bin/shepherd", "--config", "/gnu/store/4nwxw92h1j5wiayzf4z2bdv6mqgv69ym-shepherd.conf" }, "shepherd" },
        .{ "guile root-helper.scm", &[_][]const u8{ "/gnu/store/x-guile-3.0.9/bin/guile", "--no-auto-compile", "/gnu/store/07gi9r900gq4f83jgpsaa55mqb7bswd7-root-helper.scm", "--user", "me" }, "guile" },
        .{ "guile guix", &[_][]const u8{ "guile", "-L", "/home/me/guix", "x.scm" }, "guile" },
    };
    inline for (cases) |c| try t.expectEqualStrings(c[0], label(&b, c[1], c[2]));
}

test "scrub" {
    const t = std.testing;
    var b: [argv_max * 2]u8 = undefined;
    try t.expectEqualStrings("curl -H Authorization: Bearer *** https://***@x.org/a", scrub(&b, &.{ "curl", "-H", "Authorization: Bearer abc.def", "https://me:hunter2@x.org/a" }));
    try t.expectEqualStrings("tool --token=*** --password *** API_KEY=*** -v", scrub(&b, &.{ "tool", "--token=s3cret", "--password", "hunter2", "API_KEY=xyz", "-v" }));
    try t.expectEqualStrings("git push *** /gnu/store/0mcy4zq0dhdfawn7ffmf4pw31px47hmk-glibc-2.41/lib/x", scrub(&b, &.{ "git", "push", "ghp_abcdefghijklmnopqrstuvwxyz0123456789", "/gnu/store/0mcy4zq0dhdfawn7ffmf4pw31px47hmk-glibc-2.41/lib/x" }));
    try t.expectEqualStrings("/home/engstrand/projects/segel-netem/tests/test_rex_netem.py -k slow_clients", scrub(&b, &.{ "/home/engstrand/projects/segel-netem/tests/test_rex_netem.py", "-k", "slow_clients" }));
    var words: [100][]const u8 = @splat("word");
    try t.expectEqual(@as(usize, 120), try std.unicode.utf8CountCodepoints(scrub(&b, &words)));
}
