//! Configuration loader (config.toml, themes, and CLI flags).
const std = @import("std");
const sys = @import("sys");
const layout_core = @import("layout_core_malm");

pub const version = "0.1.0-malm";

pub const Rgb = struct {
    r: u8 = 0,
    g: u8 = 0,
    b: u8 = 0,
};

pub const ColorSpec = struct {
    fg: ?Rgb = null,
    bg: ?Rgb = null,
    bold: ?bool = null,
    underline: ?bool = null,
    italic: ?bool = null,
    dim: ?bool = null,
};

pub const CliArgs = struct {
    revset: ?[]const u8 = null,
    limit: u32 = 0,
    period: ?i32 = null,
    show_version: bool = false,
    show_help: bool = false,
    repo_path: ?[]const u8 = null,
};

pub const Config = struct {
    alloc: std.mem.Allocator,
    // Revisions
    revset: []u8,
    template: []u8,
    log_batching: bool = true,
    log_batch_size: u32 = 50,
    limit: u32 = 0,
    retain_bookmarks: bool = false,
    // Preview
    preview_show_at_start: bool = false,
    preview_pos: layout_core.PreviewPos = .auto,
    preview_width_pct: u16 = 50,
    preview_width_inc: u16 = 5,
    revision_cmd: std.ArrayList([]u8) = .empty,
    evolog_cmd: std.ArrayList([]u8) = .empty,
    oplog_cmd: std.ArrayList([]u8) = .empty,
    file_cmd: std.ArrayList([]u8) = .empty,
    // UI
    auto_refresh_sec: u32 = 0,
    refresh_on_focus: bool = true,
    flash_display_sec: u32 = 4,
    set_window_title: bool = false,
    theme: []u8,
    // Oplog / Git
    oplog_limit: u32 = 200,
    default_remote: []u8,
    // Styled tokens
    status_title: ColorSpec = .{ .fg = .{ .r = 0x11, .g = 0x11, .b = 0x1b }, .bg = .{ .r = 0xcb, .g = 0xa6, .b = 0xf7 }, .bold = true },
    selected_style: ColorSpec = .{ .bg = .{ .r = 0x31, .g = 0x32, .b = 0x44 } },
    choose_border: ColorSpec = .{ .fg = .{ .r = 0x45, .g = 0x47, .b = 0x5a } },
    choose_title: ColorSpec = .{ .fg = .{ .r = 0xa6, .g = 0xad, .b = 0xc8 }, .bold = true },
    choose_selected: ColorSpec = .{ .fg = .{ .r = 0x11, .g = 0x11, .b = 0x1b }, .bg = .{ .r = 0xcb, .g = 0xa6, .b = 0xf7 }, .bold = true },

    pub fn initDefault(alloc: std.mem.Allocator) !Config {
        var cfg: Config = .{
            .alloc = alloc,
            .revset = try alloc.dupe(u8, ""),
            .template = try alloc.dupe(u8, ""),
            .theme = try alloc.dupe(u8, ""),
            .default_remote = try alloc.dupe(u8, "origin"),
        };
        try setCmdList(alloc, &cfg.revision_cmd, &.{ "show", "--color", "always", "-r", "$change_id" });
        try setCmdList(alloc, &cfg.evolog_cmd, &.{ "evolog", "--color", "always", "-r", "$commit_id", "-p", "-n", "1" });
        try setCmdList(alloc, &cfg.oplog_cmd, &.{ "op", "show", "$operation_id", "--color", "always" });
        try setCmdList(alloc, &cfg.file_cmd, &.{ "diff", "--color", "always", "-r", "$change_id", "$file" });
        return cfg;
    }

    pub fn deinit(self: *Config) void {
        self.alloc.free(self.revset);
        self.alloc.free(self.template);
        self.alloc.free(self.theme);
        self.alloc.free(self.default_remote);
        freeCmdList(self.alloc, &self.revision_cmd);
        freeCmdList(self.alloc, &self.evolog_cmd);
        freeCmdList(self.alloc, &self.oplog_cmd);
        freeCmdList(self.alloc, &self.file_cmd);
    }

    pub fn loadFromDisk(self: *Config) void {
        var dir_buf: [sys.max_path_bytes]u8 = undefined;
        const cfg_dir = resolveConfigDir(&dir_buf) orelse return;
        var path_buf: [sys.max_path_bytes]u8 = undefined;
        const cfg_path = std.fmt.bufPrint(&path_buf, "{s}/config.toml", .{cfg_dir}) catch return;
        if (readFileAlloc(self.alloc, cfg_path)) |text| {
            defer self.alloc.free(text);
            self.parseToml(text);
        }
        if (self.theme.len > 0) {
            var tpath_buf: [sys.max_path_bytes]u8 = undefined;
            const tpath = std.fmt.bufPrint(&tpath_buf, "{s}/themes/{s}.toml", .{ cfg_dir, self.theme }) catch return;
            if (readFileAlloc(self.alloc, tpath)) |ttext| {
                defer self.alloc.free(ttext);
                self.parseToml(ttext);
            }
        }
    }

    pub fn parseToml(self: *Config, text: []const u8) void {
        var section: []const u8 = "";
        var lines = std.mem.splitScalar(u8, text, '\n');
        while (lines.next()) |raw_line| {
            const line = stripCommentAndTrim(raw_line);
            if (line.len == 0) continue;
            if (line[0] == '[' and line[line.len - 1] == ']') {
                section = std.mem.trim(u8, line[1 .. line.len - 1], " \t");
                continue;
            }
            const eq = std.mem.indexOfScalar(u8, line, '=') orelse continue;
            const raw_key = std.mem.trim(u8, line[0..eq], " \t");
            const key = unquote(raw_key);
            const val = std.mem.trim(u8, line[eq + 1 ..], " \t");

            if (section.len == 0) {
                if (std.mem.eql(u8, key, "limit")) {
                    if (std.fmt.parseInt(u32, val, 10)) |v| self.limit = v else |_| {}
                }
            } else if (std.mem.eql(u8, section, "revisions")) {
                if (std.mem.eql(u8, key, "revset")) {
                    replaceOwned(self.alloc, &self.revset, unquote(val));
                } else if (std.mem.eql(u8, key, "template")) {
                    replaceOwned(self.alloc, &self.template, unquote(val));
                } else if (std.mem.eql(u8, key, "log_batching")) {
                    self.log_batching = std.mem.eql(u8, val, "true");
                } else if (std.mem.eql(u8, key, "log_batch_size")) {
                    if (std.fmt.parseInt(u32, val, 10)) |v| self.log_batch_size = @max(1, v) else |_| {}
                }
            } else if (std.mem.eql(u8, section, "revisions.abandon")) {
                if (std.mem.eql(u8, key, "retain_bookmarks")) {
                    self.retain_bookmarks = std.mem.eql(u8, val, "true");
                }
            } else if (std.mem.eql(u8, section, "preview")) {
                if (std.mem.eql(u8, key, "show_at_start")) {
                    self.preview_show_at_start = std.mem.eql(u8, val, "true");
                } else if (std.mem.eql(u8, key, "show_at_bottom")) {
                    if (std.mem.eql(u8, val, "true")) self.preview_pos = .bottom;
                } else if (std.mem.eql(u8, key, "position")) {
                    const p = unquote(val);
                    if (std.mem.eql(u8, p, "bottom")) self.preview_pos = .bottom else if (std.mem.eql(u8, p, "right")) self.preview_pos = .right else self.preview_pos = .auto;
                } else if (std.mem.eql(u8, key, "width_percentage")) {
                    if (parsePercent(val)) |v| self.preview_width_pct = @intCast(std.math.clamp(v, 10, 95));
                } else if (std.mem.eql(u8, key, "width_increment_percentage")) {
                    if (parsePercent(val)) |v| self.preview_width_inc = @intCast(std.math.clamp(v, 1, 50));
                } else if (std.mem.eql(u8, key, "revision_command")) {
                    parseStringArray(self.alloc, val, &self.revision_cmd);
                } else if (std.mem.eql(u8, key, "evolog_command")) {
                    parseStringArray(self.alloc, val, &self.evolog_cmd);
                } else if (std.mem.eql(u8, key, "oplog_command")) {
                    parseStringArray(self.alloc, val, &self.oplog_cmd);
                } else if (std.mem.eql(u8, key, "file_command")) {
                    parseStringArray(self.alloc, val, &self.file_cmd);
                }
            } else if (std.mem.eql(u8, section, "ui")) {
                if (std.mem.eql(u8, key, "auto_refresh_interval")) {
                    if (std.fmt.parseInt(u32, val, 10)) |v| self.auto_refresh_sec = v else |_| {}
                } else if (std.mem.eql(u8, key, "refresh_on_focus")) {
                    self.refresh_on_focus = std.mem.eql(u8, val, "true");
                } else if (std.mem.eql(u8, key, "flash_message_display_seconds")) {
                    if (std.fmt.parseInt(u32, val, 10)) |v| self.flash_display_sec = v else |_| {}
                } else if (std.mem.eql(u8, key, "theme")) {
                    replaceOwned(self.alloc, &self.theme, unquote(val));
                } else if (std.mem.eql(u8, key, "set_window_title")) {
                    self.set_window_title = std.mem.eql(u8, val, "true");
                }
            } else if (std.mem.eql(u8, section, "oplog")) {
                if (std.mem.eql(u8, key, "limit")) {
                    if (std.fmt.parseInt(u32, val, 10)) |v| self.oplog_limit = v else |_| {}
                }
            } else if (std.mem.eql(u8, section, "git")) {
                if (std.mem.eql(u8, key, "default_remote")) {
                    const r = unquote(val);
                    if (r.len > 0) replaceOwned(self.alloc, &self.default_remote, r);
                }
            } else if (std.mem.eql(u8, section, "ui.colors") or std.mem.eql(u8, section, "colors")) {
                if (parseInlineColor(val)) |cs| {
                    if (std.mem.eql(u8, key, "status title")) {
                        self.status_title = cs;
                    } else if (std.mem.eql(u8, key, "selected")) {
                        self.selected_style = cs;
                    } else if (std.mem.eql(u8, key, "choose border")) {
                        self.choose_border = cs;
                    } else if (std.mem.eql(u8, key, "choose title")) {
                        self.choose_title = cs;
                    } else if (std.mem.eql(u8, key, "choose:selected")) {
                        self.choose_selected = cs;
                    }
                }
            }
        }
    }
};

pub fn parseCliArgs(args_it: anytype) CliArgs {
    var out: CliArgs = .{};
    _ = args_it.next(); // argv[0]
    while (args_it.next()) |arg| {
        if (std.mem.eql(u8, arg, "--version")) {
            out.show_version = true;
        } else if (std.mem.eql(u8, arg, "--help") or std.mem.eql(u8, arg, "-h")) {
            out.show_help = true;
        } else if (std.mem.eql(u8, arg, "-r") or std.mem.eql(u8, arg, "--revset")) {
            out.revset = args_it.next();
        } else if (std.mem.startsWith(u8, arg, "--revset=")) {
            out.revset = arg["--revset=".len..];
        } else if (std.mem.eql(u8, arg, "-n") or std.mem.eql(u8, arg, "--limit")) {
            if (args_it.next()) |v| {
                out.limit = std.fmt.parseInt(u32, v, 10) catch 0;
            }
        } else if (std.mem.eql(u8, arg, "-p") or std.mem.eql(u8, arg, "--period")) {
            if (args_it.next()) |v| {
                out.period = std.fmt.parseInt(i32, v, 10) catch null;
            }
        } else if (arg.len > 0 and arg[0] != '-') {
            out.repo_path = arg;
        }
    }
    return out;
}

pub fn resolveConfigDir(buf: *[sys.max_path_bytes]u8) ?[]const u8 {
    if (sys.getenv("JJUI_CONFIG_DIR")) |d| {
        if (d.len > 0) return d;
    }
    if (sys.getenv("XDG_CONFIG_HOME")) |xdg| {
        if (xdg.len > 0) {
            return std.fmt.bufPrint(buf, "{s}/jjui", .{xdg}) catch null;
        }
    }
    if (sys.getenv("HOME")) |home| {
        if (home.len > 0) {
            return std.fmt.bufPrint(buf, "{s}/.config/jjui", .{home}) catch null;
        }
    }
    return null;
}

fn readFileAlloc(alloc: std.mem.Allocator, path: []const u8) ?[]u8 {
    const fd = sys.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0) catch return null;
    defer sys.close(fd);
    var out: std.ArrayList(u8) = .empty;
    var tmp: [4096]u8 = undefined;
    while (true) {
        const n = sys.read(fd, &tmp) catch {
            out.deinit(alloc);
            return null;
        };
        if (n == 0) break;
        if (out.items.len + n > 1024 * 1024) break;
        out.appendSlice(alloc, tmp[0..n]) catch {
            out.deinit(alloc);
            return null;
        };
    }
    return out.toOwnedSlice(alloc) catch null;
}

fn stripCommentAndTrim(line: []const u8) []const u8 {
    var in_double = false;
    var in_single = false;
    var escaped = false;
    var end: usize = line.len;
    for (line, 0..) |c, i| {
        if (escaped) {
            escaped = false;
            continue;
        }
        if (in_double and c == '\\') {
            escaped = true;
            continue;
        }
        if (c == '"' and !in_single) in_double = !in_double else if (c == '\'' and !in_double) in_single = !in_single else if (c == '#' and !in_double and !in_single) {
            end = i;
            break;
        }
    }
    return std.mem.trim(u8, line[0..end], " \t\r");
}

fn unquote(s: []const u8) []const u8 {
    if (s.len >= 2 and ((s[0] == '"' and s[s.len - 1] == '"') or (s[0] == '\'' and s[s.len - 1] == '\''))) {
        return s[1 .. s.len - 1];
    }
    return s;
}

fn replaceOwned(alloc: std.mem.Allocator, dst: *[]u8, val: []const u8) void {
    const dup = alloc.dupe(u8, val) catch return;
    alloc.free(dst.*);
    dst.* = dup;
}

fn freeCmdList(alloc: std.mem.Allocator, list: *std.ArrayList([]u8)) void {
    for (list.items) |s| alloc.free(s);
    list.deinit(alloc);
}

fn setCmdList(alloc: std.mem.Allocator, list: *std.ArrayList([]u8), items: []const []const u8) !void {
    for (list.items) |s| alloc.free(s);
    list.clearRetainingCapacity();
    for (items) |it| {
        try list.append(alloc, try alloc.dupe(u8, it));
    }
}

fn parsePercent(val: []const u8) ?u32 {
    const dot = std.mem.indexOfScalar(u8, val, '.') orelse val.len;
    return std.fmt.parseInt(u32, val[0..dot], 10) catch null;
}

fn parseStringArray(alloc: std.mem.Allocator, val: []const u8, dst: *std.ArrayList([]u8)) void {
    if (val.len < 2 or val[0] != '[' or val[val.len - 1] != ']') return;
    var tmp: std.ArrayList([]u8) = .empty;
    errdefer freeCmdList(alloc, &tmp);

    const inner = val[1 .. val.len - 1];
    var i: usize = 0;
    while (i < inner.len) {
        while (i < inner.len and (inner[i] == ' ' or inner[i] == '\t' or inner[i] == ',')) : (i += 1) {}
        if (i >= inner.len) break;
        const quote = inner[i];
        if (quote != '"' and quote != '\'') break;
        i += 1;
        const start = i;
        while (i < inner.len and inner[i] != quote) : (i += 1) {
            if (quote == '"' and inner[i] == '\\' and i + 1 < inner.len) i += 1;
        }
        const item = alloc.dupe(u8, inner[start..i]) catch return;
        tmp.append(alloc, item) catch {
            alloc.free(item);
            return;
        };
        if (i < inner.len) i += 1;
    }
    if (tmp.items.len > 0) {
        for (dst.items) |s| alloc.free(s);
        dst.deinit(alloc);
        dst.* = tmp;
    } else {
        tmp.deinit(alloc);
    }
}

pub fn parseHexRgb(s: []const u8) ?Rgb {
    const hex = if (s.len > 0 and s[0] == '#') s[1..] else s;
    if (hex.len != 6) return null;
    const r = std.fmt.parseInt(u8, hex[0..2], 16) catch return null;
    const g = std.fmt.parseInt(u8, hex[2..4], 16) catch return null;
    const b = std.fmt.parseInt(u8, hex[4..6], 16) catch return null;
    return .{ .r = r, .g = g, .b = b };
}

pub fn parseInlineColor(val: []const u8) ?ColorSpec {
    var cs: ColorSpec = .{};
    if (val.len >= 2 and val[0] == '"') {
        cs.fg = parseHexRgb(unquote(val));
        return cs;
    }
    if (val.len < 2 or val[0] != '{' or val[val.len - 1] != '}') return null;
    const inner = val[1 .. val.len - 1];
    var parts = std.mem.splitScalar(u8, inner, ',');
    while (parts.next()) |raw_part| {
        const part = std.mem.trim(u8, raw_part, " \t");
        const eq = std.mem.indexOfScalar(u8, part, '=') orelse continue;
        const k = std.mem.trim(u8, part[0..eq], " \t");
        const v = std.mem.trim(u8, part[eq + 1 ..], " \t");
        if (std.mem.eql(u8, k, "fg")) {
            cs.fg = parseHexRgb(unquote(v));
        } else if (std.mem.eql(u8, k, "bg")) {
            cs.bg = parseHexRgb(unquote(v));
        } else if (std.mem.eql(u8, k, "bold")) {
            cs.bold = std.mem.eql(u8, v, "true");
        } else if (std.mem.eql(u8, k, "underline")) {
            cs.underline = std.mem.eql(u8, v, "true");
        } else if (std.mem.eql(u8, k, "italic")) {
            cs.italic = std.mem.eql(u8, v, "true");
        } else if (std.mem.eql(u8, k, "dim")) {
            cs.dim = std.mem.eql(u8, v, "true");
        }
    }
    return cs;
}
