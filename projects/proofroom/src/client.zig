//! Loopback HTTP/1.1 client for varv.web `/api/proofroom/*` using `X-Varv-Token`.
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");

pub const BlastFile = struct {
    file: []u8,
    changes: i64 = 0,
    adds: i64 = 0,
    dels: i64 = 0,
};

pub const CheckBadge = struct {
    name: []u8,
    ok: bool = true,
};

pub const ChoiceOption = struct {
    id: []u8,
    label: []u8,
    recommended: bool = false,
};

pub const Choice = struct {
    ask_id: []u8,
    asks_version: i64 = 0,
    question: []u8,
    recommended: []u8,
    reversibility: []u8,
    revision: ?[]u8 = null,
    evidence_sha: ?[]u8 = null,
    options: std.ArrayList(ChoiceOption) = .empty,

    pub fn deinit(self: *Choice, alloc: std.mem.Allocator) void {
        alloc.free(self.ask_id);
        alloc.free(self.question);
        alloc.free(self.recommended);
        alloc.free(self.reversibility);
        if (self.revision) |r| alloc.free(r);
        if (self.evidence_sha) |s| alloc.free(s);
        for (self.options.items) |o| {
            alloc.free(o.id);
            alloc.free(o.label);
        }
        self.options.deinit(alloc);
    }
};

pub const Item = struct {
    id: []u8,
    jj: []u8,
    rev: ?[]u8 = null,
    project: []u8,
    slug: []u8,
    title: []u8,
    kind: []u8, // "choice" | "proof" | "thread"
    tier: []u8, // "L2" | "L3"
    status: []u8,
    model: []u8,
    workflow: []u8,
    claim: []u8,
    summary: []u8,
    risk: []u8,
    adds: i64 = 0,
    dels: i64 = 0,
    unread: bool = false,
    blast: std.ArrayList(BlastFile) = .empty,
    checks: std.ArrayList(CheckBadge) = .empty,
    assumptions: std.ArrayList([]u8) = .empty,
    visuals: std.ArrayList([]u8) = .empty,
    choice: ?Choice = null,

    pub fn deinit(self: *Item, alloc: std.mem.Allocator) void {
        alloc.free(self.id);
        alloc.free(self.jj);
        if (self.rev) |r| alloc.free(r);
        alloc.free(self.project);
        alloc.free(self.slug);
        alloc.free(self.title);
        alloc.free(self.kind);
        alloc.free(self.tier);
        alloc.free(self.status);
        alloc.free(self.model);
        alloc.free(self.workflow);
        alloc.free(self.claim);
        alloc.free(self.summary);
        alloc.free(self.risk);
        for (self.blast.items) |b| alloc.free(b.file);
        self.blast.deinit(alloc);
        for (self.checks.items) |c| alloc.free(c.name);
        self.checks.deinit(alloc);
        for (self.assumptions.items) |a| alloc.free(a);
        self.assumptions.deinit(alloc);
        for (self.visuals.items) |v| alloc.free(v);
        self.visuals.deinit(alloc);
        if (self.choice) |*ch| ch.deinit(alloc);
    }
};

pub const StatePayload = struct {
    frozen: bool = false,
    ripe: i64 = 0,
    choices: i64 = 0,
    working: i64 = 0,
    items: std.ArrayList(Item) = .empty,

    pub fn deinit(self: *StatePayload, alloc: std.mem.Allocator) void {
        for (self.items.items) |*it| it.deinit(alloc);
        self.items.deinit(alloc);
    }
};

pub const ChatMessage = struct {
    role: []u8,
    text: []u8,

    pub fn deinit(self: *ChatMessage, alloc: std.mem.Allocator) void {
        alloc.free(self.role);
        alloc.free(self.text);
    }
};

pub const ChatPayload = struct {
    worker: []u8,
    model: []u8,
    state: []u8,
    messages: std.ArrayList(ChatMessage) = .empty,

    pub fn deinit(self: *ChatPayload, alloc: std.mem.Allocator) void {
        alloc.free(self.worker);
        alloc.free(self.model);
        alloc.free(self.state);
        for (self.messages.items) |*m| m.deinit(alloc);
        self.messages.deinit(alloc);
    }
};

pub const XrayPayload = struct {
    worker: []u8,
    state: []u8,
    model: []u8,
    workflow: []u8,
    workspace: []u8,
    wf_phase: []u8,
    busy: bool = false,
    dirty_stat: []u8,
    recent_tools: std.ArrayList([]u8) = .empty,
    milestones: std.ArrayList([]u8) = .empty,

    pub fn deinit(self: *XrayPayload, alloc: std.mem.Allocator) void {
        alloc.free(self.worker);
        alloc.free(self.state);
        alloc.free(self.model);
        alloc.free(self.workflow);
        alloc.free(self.workspace);
        alloc.free(self.wf_phase);
        alloc.free(self.dirty_stat);
        for (self.recent_tools.items) |t| alloc.free(t);
        self.recent_tools.deinit(alloc);
        for (self.milestones.items) |m| alloc.free(m);
        self.milestones.deinit(alloc);
    }
};

pub const DiffPayload = struct {
    diff: []u8,
    raw_trace: []u8,

    pub fn deinit(self: *DiffPayload, alloc: std.mem.Allocator) void {
        alloc.free(self.diff);
        alloc.free(self.raw_trace);
    }
};

pub const HttpClient = struct {
    alloc: std.mem.Allocator,
    port: u16 = 8766,
    token: []u8 = "",

    pub fn init(alloc: std.mem.Allocator) HttpClient {
        var port: u16 = 8766;
        if (sys.getenv("PROOFROOM_PORT")) |ps| {
            port = std.fmt.parseInt(u16, ps, 10) catch 8766;
        }
        const tok = loadLocalToken(alloc);
        return .{ .alloc = alloc, .port = port, .token = tok };
    }

    pub fn deinit(self: *HttpClient) void {
        if (self.token.len > 0) self.alloc.free(self.token);
    }

    pub fn get(self: *HttpClient, path: []const u8) ![]u8 {
        return self.request("GET", path, "");
    }

    pub fn postJson(self: *HttpClient, path: []const u8, body: []const u8) ![]u8 {
        return self.request("POST", path, body);
    }

    fn request(self: *HttpClient, method: []const u8, path: []const u8, body: []const u8) ![]u8 {
        const sock_rc = linux.socket(linux.AF.INET, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0);
        if (@as(isize, @bitCast(sock_rc)) < 0) return error.ConnectFailed;
        const fd: i32 = @intCast(sock_rc);
        defer _ = linux.close(fd);

        // 3s recv/send timeout so UI never hangs on a stalled backend.
        const tv = extern struct { sec: isize, usec: isize }{ .sec = 3, .usec = 0 };
        _ = linux.setsockopt(fd, linux.SOL.SOCKET, linux.SO.RCVTIMEO, std.mem.asBytes(&tv), @sizeOf(@TypeOf(tv)));
        _ = linux.setsockopt(fd, linux.SOL.SOCKET, linux.SO.SNDTIMEO, std.mem.asBytes(&tv), @sizeOf(@TypeOf(tv)));

        var addr: linux.sockaddr.in = .{
            .family = linux.AF.INET,
            .port = std.mem.nativeToBig(u16, self.port),
            .addr = std.mem.nativeToBig(u32, 0x7F000001), // 127.0.0.1
        };
        if (@as(isize, @bitCast(linux.connect(fd, @ptrCast(&addr), @sizeOf(linux.sockaddr.in)))) < 0) {
            return error.ConnectFailed;
        }

        var req: std.ArrayList(u8) = .empty;
        defer req.deinit(self.alloc);
        try req.appendSlice(self.alloc, method);
        try req.append(self.alloc, ' ');
        try req.appendSlice(self.alloc, path);
        try req.appendSlice(self.alloc, " HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n");
        if (self.token.len > 0) {
            try req.appendSlice(self.alloc, "X-Varv-Token: ");
            try req.appendSlice(self.alloc, self.token);
            try req.appendSlice(self.alloc, "\r\n");
        }
        if (body.len > 0) {
            var cl_buf: [64]u8 = undefined;
            const cl = try std.fmt.bufPrint(&cl_buf, "Content-Type: application/json\r\nContent-Length: {d}\r\n", .{body.len});
            try req.appendSlice(self.alloc, cl);
        }
        try req.appendSlice(self.alloc, "\r\n");
        try req.appendSlice(self.alloc, body);

        var off: usize = 0;
        while (off < req.items.len) {
            const rc = linux.sendto(fd, req.items[off..].ptr, req.items.len - off, linux.MSG.NOSIGNAL, null, 0);
            if (@as(isize, @bitCast(rc)) <= 0) return error.SendFailed;
            off += rc;
        }

        var resp: std.ArrayList(u8) = .empty;
        errdefer resp.deinit(self.alloc);
        var buf: [8192]u8 = undefined;
        while (resp.items.len < 4 * 1024 * 1024) {
            const rc = linux.recvfrom(fd, &buf, buf.len, 0, null, null);
            const s: isize = @bitCast(rc);
            if (s <= 0) break;
            try resp.appendSlice(self.alloc, buf[0..@intCast(s)]);
        }
        const sep = std.mem.indexOf(u8, resp.items, "\r\n\r\n") orelse return error.BadHttpResponse;
        const headers = resp.items[0..sep];
        const raw_body = resp.items[sep + 4 ..];
        const out = if (isChunked(headers))
            try decodeChunked(self.alloc, raw_body)
        else
            try self.alloc.dupe(u8, raw_body);
        resp.deinit(self.alloc);
        return out;
    }

    pub fn fetchState(self: *HttpClient) !StatePayload {
        const body = try self.get("/api/proofroom/state");
        defer self.alloc.free(body);
        return parseStateJson(self.alloc, body);
    }

    pub fn fetchDiff(self: *HttpClient, thread_id: []const u8, file_opt: ?[]const u8) !DiffPayload {
        var path: std.ArrayList(u8) = .empty;
        defer path.deinit(self.alloc);
        try path.appendSlice(self.alloc, "/api/proofroom/diff?id=");
        try appendUrlEncoded(self.alloc, &path, thread_id);
        if (file_opt) |fp| {
            if (fp.len > 0) {
                try path.appendSlice(self.alloc, "&file=");
                try appendUrlEncoded(self.alloc, &path, fp);
            }
        }
        const body = try self.get(path.items);
        defer self.alloc.free(body);
        return parseDiffJson(self.alloc, body);
    }

    pub fn fetchChat(self: *HttpClient, thread_id: []const u8) !ChatPayload {
        var path: std.ArrayList(u8) = .empty;
        defer path.deinit(self.alloc);
        try path.appendSlice(self.alloc, "/api/proofroom/chat?id=");
        try appendUrlEncoded(self.alloc, &path, thread_id);
        const body = try self.get(path.items);
        defer self.alloc.free(body);
        return parseChatJson(self.alloc, body);
    }

    pub fn fetchXray(self: *HttpClient, thread_id: []const u8) !XrayPayload {
        var path: std.ArrayList(u8) = .empty;
        defer path.deinit(self.alloc);
        try path.appendSlice(self.alloc, "/api/proofroom/xray?id=");
        try appendUrlEncoded(self.alloc, &path, thread_id);
        const body = try self.get(path.items);
        defer self.alloc.free(body);
        return parseXrayJson(self.alloc, body);
    }

    pub fn sendChat(self: *HttpClient, thread_id: []const u8, text: []const u8) !bool {
        var buf: std.ArrayList(u8) = .empty;
        defer buf.deinit(self.alloc);
        try buf.appendSlice(self.alloc, "{\"thread\":");
        try appendJsonStr(self.alloc, &buf, thread_id);
        try buf.appendSlice(self.alloc, ",\"text\":");
        try appendJsonStr(self.alloc, &buf, text);
        try buf.append(self.alloc, '}');
        const resp = try self.postJson("/api/proofroom/chat", buf.items);
        defer self.alloc.free(resp);
        return std.mem.indexOf(u8, resp, "\"error\"") == null;
    }

    pub fn capture(self: *HttpClient, text: []const u8, co_design: bool) !bool {
        var buf: std.ArrayList(u8) = .empty;
        defer buf.deinit(self.alloc);
        try buf.appendSlice(self.alloc, "{\"text\":");
        try appendJsonStr(self.alloc, &buf, text);
        try buf.appendSlice(self.alloc, if (co_design) ",\"co_design\":true}" else ",\"co_design\":false}");
        const resp = try self.postJson("/api/proofroom/capture", buf.items);
        defer self.alloc.free(resp);
        return std.mem.indexOf(u8, resp, "\"error\"") == null;
    }

    pub fn chooseOption(self: *HttpClient, thread_id: []const u8, ask_id: []const u8, asks_version: i64, option_id: []const u8) !bool {
        var buf: std.ArrayList(u8) = .empty;
        defer buf.deinit(self.alloc);
        try buf.appendSlice(self.alloc, "{\"thread\":");
        try appendJsonStr(self.alloc, &buf, thread_id);
        try buf.appendSlice(self.alloc, ",\"ask\":");
        try appendJsonStr(self.alloc, &buf, ask_id);
        var vbuf: [48]u8 = undefined;
        const vs = try std.fmt.bufPrint(&vbuf, ",\"asks-version\":{d},\"option\":", .{asks_version});
        try buf.appendSlice(self.alloc, vs);
        try appendJsonStr(self.alloc, &buf, option_id);
        try buf.append(self.alloc, '}');
        const resp = try self.postJson("/api/proofroom/choose", buf.items);
        defer self.alloc.free(resp);
        return std.mem.indexOf(u8, resp, "\"error\"") == null;
    }

    pub fn land(self: *HttpClient, it: *const Item, sealed: bool) ![]u8 {
        var buf: std.ArrayList(u8) = .empty;
        defer buf.deinit(self.alloc);
        try buf.appendSlice(self.alloc, "{\"thread\":");
        try appendJsonStr(self.alloc, &buf, it.id);
        try buf.appendSlice(self.alloc, ",\"tier\":");
        try appendJsonStr(self.alloc, &buf, it.tier);
        try buf.appendSlice(self.alloc, if (sealed) ",\"sealed\":true" else ",\"sealed\":false");
        if (it.choice) |ch| {
            try buf.appendSlice(self.alloc, ",\"ask\":");
            try appendJsonStr(self.alloc, &buf, ch.ask_id);
            if (ch.revision) |rev| {
                try buf.appendSlice(self.alloc, ",\"revision\":");
                try appendJsonStr(self.alloc, &buf, rev);
            }
            if (ch.evidence_sha) |sha| {
                try buf.appendSlice(self.alloc, ",\"evidence-sha\":");
                try appendJsonStr(self.alloc, &buf, sha);
            }
        } else if (it.rev) |rev| {
            try buf.appendSlice(self.alloc, ",\"revision\":");
            try appendJsonStr(self.alloc, &buf, rev);
        }
        try buf.append(self.alloc, '}');
        return self.postJson("/api/proofroom/land", buf.items);
    }

    pub fn unland(self: *HttpClient, thread_id: []const u8) !bool {
        var buf: std.ArrayList(u8) = .empty;
        defer buf.deinit(self.alloc);
        try buf.appendSlice(self.alloc, "{\"thread\":");
        try appendJsonStr(self.alloc, &buf, thread_id);
        try buf.append(self.alloc, '}');
        const resp = try self.postJson("/api/proofroom/unland", buf.items);
        defer self.alloc.free(resp);
        return std.mem.indexOf(u8, resp, "\"error\"") == null;
    }

    pub fn openBay(self: *HttpClient, thread_id: []const u8) !bool {
        var buf: std.ArrayList(u8) = .empty;
        defer buf.deinit(self.alloc);
        try buf.appendSlice(self.alloc, "{\"thread\":");
        try appendJsonStr(self.alloc, &buf, thread_id);
        try buf.append(self.alloc, '}');
        const resp = try self.postJson("/api/proofroom/bay", buf.items);
        defer self.alloc.free(resp);
        return std.mem.indexOf(u8, resp, "\"error\"") == null;
    }

    pub fn setFreeze(self: *HttpClient, frozen: bool) !bool {
        const body = if (frozen) "{\"frozen\":true}" else "{\"frozen\":false}";
        const resp = try self.postJson("/api/proofroom/freeze", body);
        defer self.alloc.free(resp);
        return std.mem.indexOf(u8, resp, "\"error\"") == null;
    }
};

fn loadLocalToken(alloc: std.mem.Allocator) []u8 {
    if (sys.getenv("VARV_TOKEN")) |t| {
        const tr = std.mem.trim(u8, t, " \t\r\n");
        if (tr.len > 0) return alloc.dupe(u8, tr) catch "";
    }
    var pbuf: [512]u8 = undefined;
    const tok_path = if (sys.getenv("VARV_SUPER_DIR")) |sd|
        std.fmt.bufPrint(&pbuf, "{s}/token", .{sd}) catch return ""
    else blk: {
        const home = sys.getenv("HOME") orelse return "";
        break :blk std.fmt.bufPrint(&pbuf, "{s}/.local/share/bbh/super/token", .{home}) catch return "";
    };
    const fd = sys.open(tok_path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0) catch return "";
    defer sys.close(fd);
    var rbuf: [256]u8 = undefined;
    const n = sys.read(fd, &rbuf) catch return "";
    const tr = std.mem.trim(u8, rbuf[0..n], " \t\r\n");
    if (tr.len == 0) return "";
    return alloc.dupe(u8, tr) catch "";
}

fn containsIgnoreCase(haystack: []const u8, needle: []const u8) bool {
    if (needle.len == 0 or needle.len > haystack.len) return false;
    var i: usize = 0;
    while (i + needle.len <= haystack.len) : (i += 1) {
        if (std.ascii.eqlIgnoreCase(haystack[i .. i + needle.len], needle)) return true;
    }
    return false;
}

fn isChunked(headers: []const u8) bool {
    var it = std.mem.splitSequence(u8, headers, "\r\n");
    while (it.next()) |line| {
        if (std.ascii.startsWithIgnoreCase(line, "transfer-encoding:")) {
            if (containsIgnoreCase(line, "chunked")) return true;
        }
    }
    return false;
}

pub fn decodeChunked(alloc: std.mem.Allocator, raw: []const u8) ![]u8 {
    var out: std.ArrayList(u8) = .empty;
    errdefer out.deinit(alloc);
    var pos: usize = 0;
    while (pos < raw.len) {
        const crlf = std.mem.indexOfPos(u8, raw, pos, "\r\n") orelse break;
        const size_hex = std.mem.trim(u8, raw[pos..crlf], " \t");
        const semi = std.mem.indexOfScalar(u8, size_hex, ';') orelse size_hex.len;
        const chunk_len = std.fmt.parseInt(usize, size_hex[0..semi], 16) catch break;
        pos = crlf + 2;
        if (chunk_len == 0) break;
        if (pos + chunk_len > raw.len) break;
        try out.appendSlice(alloc, raw[pos .. pos + chunk_len]);
        pos += chunk_len;
        if (pos + 2 <= raw.len and raw[pos] == '\r' and raw[pos + 1] == '\n') pos += 2;
    }
    return out.toOwnedSlice(alloc);
}

pub fn appendJsonStr(alloc: std.mem.Allocator, out: *std.ArrayList(u8), s: []const u8) !void {
    try out.append(alloc, '"');
    for (s) |c| {
        switch (c) {
            '"' => try out.appendSlice(alloc, "\\\""),
            '\\' => try out.appendSlice(alloc, "\\\\"),
            '\n' => try out.appendSlice(alloc, "\\n"),
            '\r' => try out.appendSlice(alloc, "\\r"),
            '\t' => try out.appendSlice(alloc, "\\t"),
            else => {
                if (c < 0x20) {
                    var ubuf: [6]u8 = undefined;
                    const esc = try std.fmt.bufPrint(&ubuf, "\\u{x:0>4}", .{c});
                    try out.appendSlice(alloc, esc);
                } else {
                    try out.append(alloc, c);
                }
            },
        }
    }
    try out.append(alloc, '"');
}

pub fn appendUrlEncoded(alloc: std.mem.Allocator, out: *std.ArrayList(u8), s: []const u8) !void {
    for (s) |c| {
        if (std.ascii.isAlphanumeric(c) or c == '-' or c == '_' or c == '.' or c == '~' or c == '/') {
            try out.append(alloc, c);
        } else {
            var hbuf: [3]u8 = undefined;
            const hex = try std.fmt.bufPrint(&hbuf, "%{X:0>2}", .{c});
            try out.appendSlice(alloc, hex);
        }
    }
}

fn jStr(alloc: std.mem.Allocator, obj: std.json.ObjectMap, key: []const u8, fallback: []const u8) ![]u8 {
    if (obj.get(key)) |v| {
        if (v == .string) return alloc.dupe(u8, v.string);
    }
    return alloc.dupe(u8, fallback);
}

fn jOptStr(alloc: std.mem.Allocator, obj: std.json.ObjectMap, key: []const u8) !?[]u8 {
    if (obj.get(key)) |v| {
        if (v == .string and v.string.len > 0) return try alloc.dupe(u8, v.string);
    }
    return null;
}

fn jInt(obj: std.json.ObjectMap, key: []const u8, fallback: i64) i64 {
    if (obj.get(key)) |v| {
        if (v == .integer) return v.integer;
    }
    return fallback;
}

fn jBool(obj: std.json.ObjectMap, key: []const u8, fallback: bool) bool {
    if (obj.get(key)) |v| {
        if (v == .bool) return v.bool;
    }
    return fallback;
}

pub fn parseStateJson(alloc: std.mem.Allocator, raw: []const u8) !StatePayload {
    var parsed = try std.json.parseFromSlice(std.json.Value, alloc, raw, .{});
    defer parsed.deinit();

    var out: StatePayload = .{};
    errdefer out.deinit(alloc);
    if (parsed.value != .object) return out;
    const ok_val = parsed.value.object.get("ok") orelse parsed.value;
    if (ok_val != .object) return out;
    const root = ok_val.object;

    out.frozen = jBool(root, "frozen", false);
    if (root.get("reentry")) |rv| {
        if (rv == .object) {
            out.ripe = jInt(rv.object, "ripe", 0);
            out.choices = jInt(rv.object, "choices", 0);
            out.working = jInt(rv.object, "working", 0);
        }
    }
    if (root.get("items")) |iv| {
        if (iv == .array) {
            for (iv.array.items) |elem| {
                if (elem != .object) continue;
                const o = elem.object;
                var it: Item = .{
                    .id = try jStr(alloc, o, "id", "T0"),
                    .jj = try jStr(alloc, o, "jj", "----"),
                    .rev = try jOptStr(alloc, o, "rev"),
                    .project = try jStr(alloc, o, "project", "guix"),
                    .slug = try jStr(alloc, o, "slug", "thread"),
                    .title = try jStr(alloc, o, "title", ""),
                    .kind = try jStr(alloc, o, "kind", "proof"),
                    .tier = try jStr(alloc, o, "tier", "L2"),
                    .status = try jStr(alloc, o, "status", "done"),
                    .model = try jStr(alloc, o, "model", ""),
                    .workflow = try jStr(alloc, o, "workflow", "change"),
                    .claim = try jStr(alloc, o, "claim", ""),
                    .summary = try jStr(alloc, o, "summary", ""),
                    .risk = try jStr(alloc, o, "risk", ""),
                    .adds = jInt(o, "adds", 0),
                    .dels = jInt(o, "dels", 0),
                    .unread = jBool(o, "unread", false),
                };
                errdefer it.deinit(alloc);

                if (o.get("blast")) |bv| {
                    if (bv == .array) {
                        for (bv.array.items) |be| {
                            if (be != .object) continue;
                            try it.blast.append(alloc, .{
                                .file = try jStr(alloc, be.object, "file", ""),
                                .changes = jInt(be.object, "changes", 0),
                                .adds = jInt(be.object, "adds", 0),
                                .dels = jInt(be.object, "dels", 0),
                            });
                        }
                    }
                }
                if (o.get("checks")) |cv| {
                    if (cv == .array) {
                        for (cv.array.items) |ce| {
                            if (ce != .object) continue;
                            try it.checks.append(alloc, .{
                                .name = try jStr(alloc, ce.object, "name", "check"),
                                .ok = jBool(ce.object, "ok", true),
                            });
                        }
                    }
                }
                if (o.get("assumptions")) |av| {
                    if (av == .array) {
                        for (av.array.items) |ae| {
                            if (ae == .string) try it.assumptions.append(alloc, try alloc.dupe(u8, ae.string));
                        }
                    }
                }
                if (o.get("visuals")) |vv| {
                    if (vv == .array) {
                        for (vv.array.items) |ve| {
                            if (ve == .string) try it.visuals.append(alloc, try alloc.dupe(u8, ve.string));
                        }
                    }
                }
                if (o.get("choice")) |chv| {
                    if (chv == .object) {
                        const co = chv.object;
                        var ch: Choice = .{
                            .ask_id = try jStr(alloc, co, "ask_id", ""),
                            .asks_version = jInt(co, "asks_version", 0),
                            .question = try jStr(alloc, co, "question", ""),
                            .recommended = try jStr(alloc, co, "recommended", ""),
                            .reversibility = try jStr(alloc, co, "reversibility", "undoable"),
                            .revision = try jOptStr(alloc, co, "revision"),
                            .evidence_sha = try jOptStr(alloc, co, "evidence_sha"),
                        };
                        errdefer ch.deinit(alloc);
                        if (co.get("options")) |ov| {
                            if (ov == .array) {
                                for (ov.array.items) |oe| {
                                    if (oe != .object) continue;
                                    try ch.options.append(alloc, .{
                                        .id = try jStr(alloc, oe.object, "id", ""),
                                        .label = try jStr(alloc, oe.object, "label", ""),
                                        .recommended = jBool(oe.object, "recommended", false),
                                    });
                                }
                            }
                        }
                        it.choice = ch;
                    }
                }
                try out.items.append(alloc, it);
            }
        }
    }
    return out;
}

pub fn parseDiffJson(alloc: std.mem.Allocator, raw: []const u8) !DiffPayload {
    var parsed = try std.json.parseFromSlice(std.json.Value, alloc, raw, .{});
    defer parsed.deinit();
    const ok_val = if (parsed.value == .object) (parsed.value.object.get("ok") orelse parsed.value) else parsed.value;
    if (ok_val != .object) {
        return .{ .diff = try alloc.dupe(u8, ""), .raw_trace = try alloc.dupe(u8, "") };
    }
    return .{
        .diff = try jStr(alloc, ok_val.object, "diff", ""),
        .raw_trace = try jStr(alloc, ok_val.object, "raw_trace", ""),
    };
}

pub fn parseChatJson(alloc: std.mem.Allocator, raw: []const u8) !ChatPayload {
    var parsed = try std.json.parseFromSlice(std.json.Value, alloc, raw, .{});
    defer parsed.deinit();
    const ok_val = if (parsed.value == .object) (parsed.value.object.get("ok") orelse parsed.value) else parsed.value;
    if (ok_val != .object) {
        return .{
            .worker = try alloc.dupe(u8, ""),
            .model = try alloc.dupe(u8, ""),
            .state = try alloc.dupe(u8, "idle"),
        };
    }
    const o = ok_val.object;
    var out: ChatPayload = .{
        .worker = try jStr(alloc, o, "worker", ""),
        .model = try jStr(alloc, o, "model", ""),
        .state = try jStr(alloc, o, "state", "done"),
    };
    errdefer out.deinit(alloc);
    if (o.get("messages")) |mv| {
        if (mv == .array) {
            for (mv.array.items) |me| {
                if (me != .object) continue;
                try out.messages.append(alloc, .{
                    .role = try jStr(alloc, me.object, "role", "assistant"),
                    .text = try jStr(alloc, me.object, "text", ""),
                });
            }
        }
    }
    return out;
}

pub fn parseXrayJson(alloc: std.mem.Allocator, raw: []const u8) !XrayPayload {
    var parsed = try std.json.parseFromSlice(std.json.Value, alloc, raw, .{});
    defer parsed.deinit();
    const ok_val = if (parsed.value == .object) (parsed.value.object.get("ok") orelse parsed.value) else parsed.value;
    if (ok_val != .object) {
        return .{
            .worker = try alloc.dupe(u8, ""),
            .state = try alloc.dupe(u8, "idle"),
            .model = try alloc.dupe(u8, ""),
            .workflow = try alloc.dupe(u8, ""),
            .workspace = try alloc.dupe(u8, ""),
            .wf_phase = try alloc.dupe(u8, ""),
            .dirty_stat = try alloc.dupe(u8, ""),
        };
    }
    const o = ok_val.object;
    var out: XrayPayload = .{
        .worker = try jStr(alloc, o, "worker", ""),
        .state = try jStr(alloc, o, "state", "done"),
        .model = try jStr(alloc, o, "model", ""),
        .workflow = try jStr(alloc, o, "workflow", ""),
        .workspace = try jStr(alloc, o, "workspace", ""),
        .wf_phase = try jStr(alloc, o, "wf_phase", ""),
        .busy = jBool(o, "busy", false),
        .dirty_stat = try jStr(alloc, o, "dirty_stat", ""),
    };
    errdefer out.deinit(alloc);
    if (o.get("recent_tools")) |tv| {
        if (tv == .array) {
            for (tv.array.items) |te| {
                if (te == .string) try out.recent_tools.append(alloc, try alloc.dupe(u8, te.string));
            }
        }
    }
    if (o.get("milestones")) |mv| {
        if (mv == .array) {
            for (mv.array.items) |me| {
                if (me == .string) try out.milestones.append(alloc, try alloc.dupe(u8, me.string));
            }
        }
    }
    return out;
}
