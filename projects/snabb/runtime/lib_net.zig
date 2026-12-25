const std = @import("std");
const sys = @import("sys");
const value = @import("value.zig");
const err = @import("err.zig");
const coll = @import("coll.zig");
const num = @import("num.zig");
const str = @import("str.zig");
const lib_str = @import("lib_str.zig");
const limits = @import("limits.zig");
const builtins = @import("builtins.zig");
const Entry = builtins.Entry;
const arity = builtins.implArity;
const strArg = builtins.strArg;
const Value = value.Value;
const E = err.Error;

const raw = @import("raw.zig");
const gpa = raw.page;

var client: ?std.http.Client = null;
var cert_file_err: ?anyerror = null;

fn theClient() *std.http.Client {
    if (client == null) {
        const io = sys.threadedIo();
        client = .{ .allocator = gpa.stdAlloc(), .io = io };
        if (sys.getenv("SSL_CERT_FILE")) |p| {
            if (p.len > 0) {
                const now = std.Io.Clock.real.now(io);
                const add_res = if (std.fs.path.isAbsolute(p))
                    client.?.ca_bundle.addCertsFromFilePathAbsolute(gpa.stdAlloc(), io, now, p)
                else
                    client.?.ca_bundle.addCertsFromFilePath(gpa.stdAlloc(), io, now, std.Io.Dir.cwd(), p);
                if (add_res) |_| {
                    if (client.?.ca_bundle.map.count() > 0) {
                        client.?.now = now;
                    } else {
                        std.debug.print("snabb: SSL_CERT_FILE '{s}' contained no usable certificates\n", .{p});
                        cert_file_err = error.CertificateBundleLoadFailure;
                    }
                } else |e| {
                    std.debug.print("snabb: failed to load SSL_CERT_FILE '{s}': {s}\n", .{ p, @errorName(e) });
                    cert_file_err = error.CertificateBundleLoadFailure;
                }
            }
        }
    }
    return &client.?;
}

fn netError(e: anyerror, host: []const u8) E {
    return switch (e) {
        error.ConnectionRefused, error.NetworkUnreachable, error.ConnectionTimedOut, error.HostUnreachable => err.throwf(.ConnectException, "", .{}),
        error.UnknownHostName, error.NameServerFailure, error.TemporaryNameServerFailure, error.HostLacksNetworkAddresses, error.NoAddressReturned => err.throwf(.ConnectException, "", .{}),
        error.TlsInitializationFailed, error.TlsFailure, error.TlsAlert, error.TlsCertificateNotVerified, error.CertificateBundleLoadFailure => err.throwf(.SSLHandshakeException, "{s}: {s}", .{ host, @errorName(e) }),
        error.UnsupportedUriScheme => err.throwf(.IllegalArgumentException, "invalid URI scheme", .{}),
        error.UriMissingHost => err.throwf(.IllegalArgumentException, "unsupported URI", .{}),
        error.StreamTooLong => err.throwf(.IOException, "response body over limits.http_body_max", .{}),
        else => err.throwf(.IOException, "{s}", .{@errorName(e)}),
    };
}

fn monoMs() i64 {
    return @intCast(sys.monotonicNs() / std.time.ns_per_ms);
}

/// How long an exchange may take, in ms (0: no limit), and the limit it passed.
/// connect_ms bounds each time it connects, request_ms the whole of it.
const Watch = struct {
    connect_ms: i64,
    request_ms: i64,
    start: i64,
    /// When it began to connect; 0 once it has a connection.
    connecting_since: std.atomic.Value(i64),
    expired: std.atomic.Value(Expired) = .init(.none),

    const Expired = enum(u8) { none, connect, request };

    fn init(connect_ms: i64, request_ms: i64) Watch {
        const now = monoMs();
        return .{ .connect_ms = connect_ms, .request_ms = request_ms, .start = now, .connecting_since = .init(now) };
    }

    /// The ms to wait before looking again, or -1 for no limit; 0 when a
    /// limit has passed.
    fn left(w: *Watch) i64 {
        const now = monoMs();
        const since = w.connecting_since.load(.acquire);
        var ms: i64 = std.math.maxInt(i64);
        if (w.request_ms > 0) ms = w.start + w.request_ms - now;
        // A retry connects again without waking the waiter, so it never
        // sleeps past the earliest time such a connect could run out.
        if (w.connect_ms > 0) ms = @min(ms, if (since == 0) w.connect_ms else since + w.connect_ms - now);
        if (ms == std.math.maxInt(i64)) return -1;
        if (ms > 0) return ms;
        w.expired.store(if (since == 0) .request else .connect, .release);
        return 0;
    }
};

/// Runs f(job) on a thread while other fibers go on. When WATCH runs out,
/// the job is cancelled: the call it blocks in fails with error.Canceled.
fn offThread(comptime f: anytype, job: anytype, watch: ?*Watch) E!void {
    const fiber = @import("lib_fiber.zig");
    const io = theClient().io;
    const fds = sys.pipe2(.{ .CLOEXEC = true }) catch return err.throwf(.IOException, "pipe failed", .{});
    defer sys.close(fds[0]);
    const Run = struct {
        fn run(j: @TypeOf(job), w: posix.fd_t) void {
            f(j);
            _ = sys.write(w, "x") catch {};
            sys.close(w);
        }
    };
    var task = io.concurrent(Run.run, .{ job, fds[1] }) catch {
        sys.close(fds[1]);
        return err.throwf(.OutOfMemoryError, "unable to create native thread", .{});
    };
    var tries: u32 = 0;
    while (tries < std.math.maxInt(u32)) : (tries += 1) {
        const ms = if (watch) |w| w.left() else -1;
        if (ms == 0) return task.cancel(io);
        const woke = fiber.park(0, fds[0], posix.POLL.IN, ms) catch .none;
        if (woke == .fd) break;
    }
    task.await(io);
}

const Exchange = struct {
    arena: raw.Arena,
    method: std.http.Method,
    uri: std.Uri,
    host: []const u8,
    user_agent: std.http.Client.Request.Headers.Value,
    content_type: std.http.Client.Request.Headers.Value,
    authorization: std.http.Client.Request.Headers.Value,
    host_header: std.http.Client.Request.Headers.Value = .default,
    hdrs: []std.http.Header,
    body: ?[]const u8,
    status: i64 = 0,
    version: std.http.Version = .@"HTTP/1.1",
    head: raw.List(std.http.Header) = .empty,
    resp: []u8 = &.{},
    fail: ?anyerror = null,
    watch: Watch,
};

fn exchange(j: *Exchange) void {
    exchangeOr(j) catch |e| {
        var last = e;
        var tries: usize = 0;
        while (stale(last) and idempotent(j.method) and tries <= theClient().connection_pool.free_size) : (tries += 1) {
            // Only the first call after a cancel fails: a retry would run on.
            if (j.watch.expired.load(.acquire) != .none) break;
            j.watch.connecting_since.store(monoMs(), .release);
            j.head = .empty;
            j.status = 0;
            j.resp = &.{};
            exchangeOr(j) catch |e2| {
                last = e2;
                continue;
            };
            return;
        }
        j.fail = last;
    };
}

fn stale(e: anyerror) bool {
    return switch (e) {
        error.WriteFailed, error.ReadFailed, error.EndOfStream, error.HttpConnectionClosing, error.ConnectionResetByPeer, error.BrokenPipe => true,
        else => false,
    };
}

fn idempotent(m: std.http.Method) bool {
    return switch (m) {
        .GET, .HEAD, .PUT, .DELETE, .OPTIONS, .TRACE => true,
        else => false,
    };
}

fn exchangeOr(j: *Exchange) !void {
    const c = theClient();
    const conn = try connect(c, j.uri, j.host);
    j.watch.connecting_since.store(0, .release);
    var req = try c.request(j.method, j.uri, .{
        .connection = conn,
        .redirect_behavior = .unhandled,
        .keep_alive = true,
        .headers = .{
            .user_agent = j.user_agent,
            .accept_encoding = .omit,
            .content_type = j.content_type,
            .authorization = j.authorization,
            .host = j.host_header,
        },
        .extra_headers = j.hdrs,
    });
    defer req.deinit();
    errdefer req.connection.?.closing = true;
    req.accept_encoding = @splat(true);
    if (j.body) |b| {
        req.transfer_encoding = .{ .content_length = b.len };
        var bw = try req.sendBodyUnflushed(&.{});
        try bw.writer.writeAll(b);
        try bw.end();
        try req.connection.?.flush();
    } else {
        try req.sendBodiless();
    }
    var response = try req.receiveHead(&.{});
    const a = j.arena.allocator();
    var it = response.head.iterateHeaders();
    while (it.next()) |h| {
        if (j.head.items().len == limits.http_headers_max) break;
        try j.head.append(a, .{ .name = try a.dupe(u8, h.name), .value = try a.dupe(u8, h.value) });
    }
    j.status = @backingInt(response.head.status);
    j.version = response.head.version;
    var transfer: [64]u8 = undefined;
    const rd = bodyReader(&response, &transfer);
    j.resp = rd.allocRemaining(a.stdAlloc(), .limited(limits.http_body_max)) catch |e| switch (e) {
        error.ReadFailed => return response.bodyErr() orelse error.ReadFailed,
        else => return e,
    };
}

/// The response's body, as HttpClient reads it. Zig's Response.reader reads
/// none for PUT or TRACE (Method.responseHasBody), where servers send one:
/// Chrome's PUT /json/new answers with its target's JSON. Only a HEAD's
/// response and a 1xx, 204 or 304 end at the head (RFC 9112, 6.3): read as
/// an empty body, so the connection goes back to the pool rather than
/// waiting for an end of stream a kept-alive server never sends.
fn bodyReader(response: *std.http.Client.Response, transfer: []u8) *std.Io.Reader {
    const head = &response.head;
    const req = response.request;
    const bodiless = req.method == .HEAD or head.status.class() == .informational or
        head.status == .no_content or head.status == .not_modified;
    if (bodiless) return req.reader.bodyReader(transfer, .none, 0);
    return req.reader.bodyReader(transfer, head.transfer_encoding, head.content_length);
}

fn oom() E {
    return err.throwf(.OutOfMemoryError, "no memory for an HTTP request", .{});
}

fn httpSend(args: []Value) E!Value {
    try arity(args, 6, "http-send*");
    try @import("lib_sim.zig").guardSyscall("http-send*");
    const method_name = try strArg(args[0], "method");
    const method = std.meta.stringToEnum(std.http.Method, method_name) orelse
        return err.throwf(.IllegalArgumentException, "invalid method: {s}", .{method_name});
    var j: Exchange = .{
        .arena = raw.Arena.init(gpa),
        .method = method,
        .uri = undefined,
        .host = "",
        .user_agent = .{ .override = "Java-http-client/25.0.4" },
        .content_type = .omit,
        .authorization = .default,
        .hdrs = &.{},
        .body = null,
        .watch = undefined,
    };
    defer j.arena.deinit();
    const a = j.arena.allocator();
    const url = a.dupe(u8, try strArg(args[1], "url")) catch return oom();
    j.uri = std.Uri.parse(url) catch return err.throwf(.IllegalArgumentException, "invalid URI: {s}", .{url});
    var host_buf: [std.Io.net.HostName.max_len]u8 = undefined;
    const host_name: []const u8 = if (std.Io.net.HostName.fromUri(j.uri, &host_buf)) |h| h.bytes else |_| "";
    j.host = a.dupe(u8, host_name) catch return oom();

    var hdrs: [limits.http_headers_max]std.http.Header = undefined;
    var nh: usize = 0;
    if (args[2] != .nil) {
        if (!args[2].is(.vector)) return err.throwf(.IllegalArgumentException, "headers must be a vector", .{});
        const len = coll.vecCount(args[2]);
        var i: u32 = 0;
        while (i + 1 < len) : (i += 2) {
            const n = a.dupe(u8, try strArg(coll.vecNth(args[2], i), "header name")) catch return oom();
            const v = a.dupe(u8, try strArg(coll.vecNth(args[2], i + 1), "header value")) catch return oom();
            if (std.ascii.eqlIgnoreCase(n, "user-agent")) {
                j.user_agent = .{ .override = v };
            } else if (std.ascii.eqlIgnoreCase(n, "content-type")) {
                j.content_type = .{ .override = v };
            } else if (std.ascii.eqlIgnoreCase(n, "authorization")) {
                j.authorization = .{ .override = v };
            } else if (std.ascii.eqlIgnoreCase(n, "host")) {
                j.host_header = .{ .override = v };
            } else {
                if (nh == hdrs.len) return err.throwf(.IllegalArgumentException, "too many headers (limits.http_headers_max)", .{});
                hdrs[nh] = .{ .name = n, .value = v };
                nh += 1;
            }
        }
    }
    j.hdrs = hdrs[0..nh];
    j.body = if (args[3] != .nil) (a.dupe(u8, try lib_str.bytesArg(args[3])) catch return oom()) else if (method.requestHasBody()) "" else null;

    j.watch = .init(@max(0, try msArg(args[4])), @max(0, try msArg(args[5])));
    try offThread(exchange, &j, &j.watch);
    if (j.fail) |e| return switch (j.watch.expired.load(.acquire)) {
        .none => netError(e, j.host),
        .connect => err.throwf(.HttpConnectTimeoutException, "HTTP connect timed out", .{}),
        .request => err.throwf(.HttpTimeoutException, "request timed out", .{}),
    };

    var hv = coll.empty_vector;
    for (j.head.items()) |h| {
        hv = try coll.vecConj(hv, try str.fromBytes(h.name));
        hv = try coll.vecConj(hv, try str.fromBytes(h.value));
    }
    const version: []const u8 = switch (j.version) {
        .@"HTTP/1.0" => "HTTP_1_0",
        .@"HTTP/1.1" => "HTTP_1_1",
    };
    return coll.vectorFrom(&.{ try num.makeLong(j.status), try str.fromBytes(version), hv, try lib_str.byteArray(j.resp) });
}

fn connect(c: *std.http.Client, uri: std.Uri, host: []const u8) !*std.http.Client.Connection {
    const protocol = std.http.Client.Protocol.fromUri(uri) orelse return error.UnsupportedUriScheme;
    if (protocol == .tls) {
        if (cert_file_err) |e| return e;
    }
    const port: u16 = uri.port orelse switch (protocol) {
        .plain => 80,
        .tls => 443,
    };
    if (host.len == 0) return error.UriMissingHost;
    const name = std.Io.net.HostName.init(host) catch return error.UnknownHostName;
    return c.connectTcpOptions(.{ .host = name, .port = port, .protocol = protocol });
}

fn resolve(args: []Value) E!Value {
    try arity(args, 1, "net-resolve*");
    const host = try strArg(args[0], "host");
    const list = getAddressList(gpa, host, 0) catch
        return err.throwf(.UnknownHostException, "{s}: Name or service not known", .{host});
    defer list.deinit();
    var out = coll.empty_vector;
    inline for (.{ std.posix.AF.INET, std.posix.AF.INET6 }) |fam| {
        for (list.addrs) |a| {
            if (a.any.family != fam) continue;
            var buf: [64]u8 = undefined;
            var w = std.Io.Writer.fixed(&buf);
            a.format(&w) catch continue;
            var s = w.buffered();
            if (std.mem.lastIndexOfScalar(u8, s, ':')) |i| s = s[0..i];
            if (s.len > 1 and s[0] == '[') s = s[1 .. s.len - 1];
            out = try coll.vecConj(out, try str.fromBytes(s));
        }
    }
    return out;
}

fn hostname(args: []Value) E!Value {
    try arity(args, 0, "net-hostname*");
    const u = std.posix.uname();
    return str.fromBytes(std.mem.sliceTo(&u.nodename, 0));
}

const posix = std.posix;
const IpAddress = std.Io.net.IpAddress;

const Address = extern union {
    any: posix.sockaddr,
    in: posix.sockaddr.in,
    in6: posix.sockaddr.in6,
    un: posix.sockaddr.un,

    fn initUnix(path: []const u8) error{NameTooLong}!Address {
        var a: Address = .{ .un = .{ .family = posix.AF.UNIX, .path = @splat(0) } };
        if (path.len >= a.un.path.len) return error.NameTooLong;
        @memcpy(a.un.path[0..path.len], path);
        return a;
    }

    fn fromIp(ip: IpAddress) Address {
        return switch (ip) {
            .ip4 => |v| .{ .in = .{ .port = std.mem.nativeToBig(u16, v.port), .addr = @bitCast(v.bytes) } },
            .ip6 => |v| .{ .in6 = .{ .port = std.mem.nativeToBig(u16, v.port), .flowinfo = v.flow, .addr = v.bytes, .scope_id = v.interface.index } },
        };
    }

    fn toIp(a: *const Address) IpAddress {
        return switch (a.any.family) {
            posix.AF.INET6 => .{ .ip6 = .{ .port = std.mem.bigToNative(u16, a.in6.port), .bytes = a.in6.addr, .flow = a.in6.flowinfo, .interface = .{ .index = a.in6.scope_id } } },
            else => .{ .ip4 = .{ .port = std.mem.bigToNative(u16, a.in.port), .bytes = @bitCast(a.in.addr) } },
        };
    }

    fn parseIp(host: []const u8, port: u16) !Address {
        return fromIp(try IpAddress.parse(host, port));
    }

    fn initPosix(p: *const posix.sockaddr) Address {
        var a: Address = undefined;
        switch (p.family) {
            posix.AF.INET => a.in = @as(*const posix.sockaddr.in, @ptrCast(@alignCast(p))).*,
            posix.AF.INET6 => a.in6 = @as(*const posix.sockaddr.in6, @ptrCast(@alignCast(p))).*,
            else => a.un = @as(*const posix.sockaddr.un, @ptrCast(@alignCast(p))).*,
        }
        return a;
    }

    fn getPort(a: *const Address) u16 {
        return switch (a.any.family) {
            posix.AF.INET, posix.AF.INET6 => a.toIp().getPort(),
            else => 0,
        };
    }

    fn getOsSockLen(a: *const Address) posix.socklen_t {
        return switch (a.any.family) {
            posix.AF.INET => @sizeOf(posix.sockaddr.in),
            posix.AF.INET6 => @sizeOf(posix.sockaddr.in6),
            else => @sizeOf(posix.sockaddr.un),
        };
    }

    pub fn format(a: *const Address, w: *std.Io.Writer) std.Io.Writer.Error!void {
        try a.toIp().format(w);
    }
};

const AddressList = struct {
    addrs: []Address,

    fn deinit(l: AddressList) void {
        gpa.free(l.addrs);
    }
};

fn getAddressList(a: raw.Allocator, host: []const u8, port: u16) !AddressList {
    var out: raw.List(Address) = .empty;
    errdefer out.deinit(a);
    if (IpAddress.parse(host, port)) |ip| {
        try out.append(a, .fromIp(ip));
        return .{ .addrs = try out.toOwnedSlice(a) };
    } else |_| {}
    const io = sys.threadedIo();
    const name = std.Io.net.HostName.init(host) catch return error.UnknownHostName;
    var results: [32]std.Io.net.HostName.LookupResult = undefined;
    var queue: std.Io.Queue(std.Io.net.HostName.LookupResult) = .init(&results);
    try name.lookup(io, &queue, .{ .port = port });
    while (queue.getOne(io)) |r| switch (r) {
        .address => |ip| try out.append(a, .fromIp(ip)),
        .canonical_name => {},
    } else |e| switch (e) {
        error.Closed => {},
        error.Canceled => return e,
    }
    if (out.items().len == 0) return error.UnknownHostName;
    return .{ .addrs = try out.toOwnedSlice(a) };
}

fn fdArg(v: Value) E!posix.fd_t {
    const n = try num.toLong(v);
    if (n < 0 or n > std.math.maxInt(i32)) return err.throwf(.SocketException, "Socket is closed", .{});
    return @intCast(n);
}

fn msArg(v: Value) E!i32 {
    const n = try num.toLong(v);
    return if (n <= 0) -1 else @intCast(@min(n, std.math.maxInt(i32)));
}

fn waitFd(fd: posix.fd_t, events: i16, ms: i32) E!bool {
    if (ms == 0) {
        var fds = [_]posix.pollfd{.{ .fd = fd, .events = events, .revents = 0 }};
        const n = posix.poll(&fds, 0) catch return err.throwf(.SocketException, "poll failed", .{});
        return n > 0;
    }
    const rt = @import("rt.zig");
    const gen = rt.fdGen(fd);
    const woke = (try @import("lib_fiber.zig").park(0, fd, events, ms)) == .fd;
    if (rt.fdGen(fd) != gen) return err.throwf(.SocketException, "Socket closed", .{});
    return woke;
}

fn sockConnect(args: []Value) E!Value {
    try arity(args, 3, "sock-connect*");
    try @import("lib_sim.zig").guardSyscall("sock-connect*");
    const host = try strArg(args[0], "host");
    const port_l = try num.toLong(args[1]);
    if (port_l < 0 or port_l > 65535) return err.throwf(.IllegalArgumentException, "port out of range:{d}", .{port_l});
    const ms = try msArg(args[2]);
    const list = getAddressList(gpa, host, @intCast(port_l)) catch
        return err.throwf(.UnknownHostException, "{s}", .{host});
    defer list.deinit();
    var order: [64]Address = undefined;
    var n: usize = 0;
    for (list.addrs) |a| if (a.any.family == posix.AF.INET and n < order.len) {
        order[n] = a;
        n += 1;
    };
    for (list.addrs) |a| if (a.any.family != posix.AF.INET and n < order.len) {
        order[n] = a;
        n += 1;
    };
    if (n == 0) return err.throwf(.UnknownHostException, "{s}", .{host});
    var refused = false;
    for (order[0..n]) |a| {
        const fd = sys.socket(a.any.family, posix.SOCK.STREAM | posix.SOCK.CLOEXEC | posix.SOCK.NONBLOCK, posix.IPPROTO.TCP) catch continue;
        sys.connect(fd, &a.any, a.getOsSockLen()) catch |e| switch (e) {
            error.WouldBlock, error.ConnectionPending => {
                if (!(try waitFd(fd, posix.POLL.OUT, ms))) {
                    @import("rt.zig").closeFd(fd);
                    return err.throwf(.SocketTimeoutException, "Connect timed out", .{});
                }
                sys.getsockoptError(fd) catch |e2| {
                    @import("rt.zig").closeFd(fd);
                    if (e2 == error.ConnectionRefused) refused = true;
                    continue;
                };
            },
            error.ConnectionRefused => {
                sys.close(fd);
                refused = true;
                continue;
            },
            else => {
                sys.close(fd);
                continue;
            },
        };
        const fl = sys.fcntl(fd, posix.F.GETFL, 0) catch 0;
        _ = sys.fcntl(fd, posix.F.SETFL, fl & ~@as(usize, 1 << @bitOffsetOf(posix.O, "NONBLOCK"))) catch {};
        return num.makeLong(fd);
    }
    if (refused) return err.throwf(.ConnectException, "Connection refused", .{});
    return err.throwf(.ConnectException, "Network is unreachable", .{});
}

fn sockRead(args: []Value) E!Value {
    try arity(args, 3, "sock-read*");
    const fd = try fdArg(args[0]);
    const max: usize = @intCast(@max(1, @min(try num.toLong(args[1]), 1 << 20)));
    const ms = try msArg(args[2]);
    const rt = @import("rt.zig");
    const gen = rt.fdGen(fd);
    var buf: [1 << 16]u8 = undefined;
    const r = try @import("lib_fiber.zig").parkRead(fd, buf[0..@min(max, buf.len)], ms);
    if (rt.fdGen(fd) != gen) return err.throwf(.SocketException, "Socket closed", .{});
    return switch (r) {
        .timeout => err.throwf(.SocketTimeoutException, "Read timed out", .{}),
        .ok => |got| if (got == 0) .nil else lib_str.byteArray(buf[0..got]),
        .err => |e| switch (e) {
            .CONNRESET => err.throwf(.SocketException, "Connection reset", .{}),
            .BADF, .INVAL => err.throwf(.SocketException, "Socket closed", .{}),
            else => err.throwf(.SocketException, "{s}", .{@tagName(e)}),
        },
    };
}

fn sockWrite(args: []Value) E!Value {
    try arity(args, 2, "sock-write*");
    @import("lib_proc.zig").ignoreSigpipe();
    const fd = try fdArg(args[0]);
    const bytes = try lib_str.bytesArg(args[1]);
    const rt = @import("rt.zig");
    const gen = rt.fdGen(fd);
    var off: usize = 0;
    var tries: u32 = 0;
    while (off < bytes.len and tries < 1 << 20) : (tries += 1) {
        const r = try @import("lib_fiber.zig").parkWrite(fd, bytes[off..], -1);
        if (rt.fdGen(fd) != gen) return err.throwf(.SocketException, "Socket closed", .{});
        switch (r) {
            .ok => |k| off += k,
            .timeout => continue,
            .err => |e| switch (e) {
                .AGAIN => continue,
                .PIPE => return err.throwf(.SocketException, "Broken pipe", .{}),
                .CONNRESET => return err.throwf(.SocketException, "Connection reset", .{}),
                .BADF, .INVAL => return err.throwf(.SocketException, "Socket closed", .{}),
                else => return err.throwf(.SocketException, "{s}", .{@tagName(e)}),
            },
        }
    }
    return .nil;
}

fn sockClose(args: []Value) E!Value {
    try arity(args, 1, "sock-close*");
    @import("rt.zig").closeFd(try fdArg(args[0]));
    return .nil;
}

fn sockConnectUnix(args: []Value) E!Value {
    try arity(args, 1, "sock-connect-unix*");
    try @import("lib_sim.zig").guardSyscall("sock-connect-unix*");
    const path = try strArg(args[0], "path");
    const addr = Address.initUnix(path) catch return err.throwf(.SocketException, "Unix domain path too long", .{});
    const fd = sys.socket(posix.AF.UNIX, posix.SOCK.STREAM | posix.SOCK.CLOEXEC, 0) catch
        return err.throwf(.SocketException, "socket failed", .{});
    errdefer sys.close(fd);
    sys.connect(fd, &addr.any, addr.getOsSockLen()) catch |e| return err.throwf(.SocketException, "{s}", .{switch (e) {
        error.FileNotFound => "No such file or directory",
        error.ConnectionRefused => "Connection refused",
        error.AccessDenied, error.PermissionDenied => "Permission denied",
        else => @errorName(e),
    }});
    return num.makeLong(fd);
}

fn sockListenUnix(args: []Value) E!Value {
    try arity(args, 2, "sock-listen-unix*");
    try @import("lib_sim.zig").guardSyscall("sock-listen-unix*");
    const path = try strArg(args[0], "path");
    const addr = Address.initUnix(path) catch return err.throwf(.SocketException, "Unix domain path too long", .{});
    const fd = sys.socket(posix.AF.UNIX, posix.SOCK.STREAM | posix.SOCK.CLOEXEC, 0) catch
        return err.throwf(.SocketException, "socket failed", .{});
    errdefer sys.close(fd);
    sys.bind(fd, &addr.any, addr.getOsSockLen()) catch |e| switch (e) {
        error.AddressInUse => return err.throwf(.BindException, "Address already in use", .{}),
        else => return err.throwf(.SocketException, "{s}", .{@errorName(e)}),
    };
    const backlog: u31 = @intCast(@max(1, @min(try num.toLong(args[1]), 4096)));
    sys.listen(fd, backlog) catch return err.throwf(.SocketException, "listen failed", .{});
    return num.makeLong(fd);
}

fn sockListen(args: []Value) E!Value {
    try arity(args, 3, "sock-listen*");
    try @import("lib_sim.zig").guardSyscall("sock-listen*");
    const host = try strArg(args[0], "host");
    const port_l = try num.toLong(args[1]);
    if (port_l < 0 or port_l > 65535) return err.throwf(.IllegalArgumentException, "Port value out of range: {d}", .{port_l});
    const addr = Address.parseIp(host, @intCast(port_l)) catch return err.throwf(.SocketException, "Unresolved address", .{});
    const fd = sys.socket(addr.any.family, posix.SOCK.STREAM | posix.SOCK.CLOEXEC, posix.IPPROTO.TCP) catch
        return err.throwf(.SocketException, "socket failed", .{});
    errdefer sys.close(fd);
    posix.setsockopt(fd, posix.SOL.SOCKET, posix.SO.REUSEADDR, &std.mem.toBytes(@as(c_int, 1))) catch {};
    sys.bind(fd, &addr.any, addr.getOsSockLen()) catch |e| switch (e) {
        error.AddressInUse => return err.throwf(.BindException, "Address already in use", .{}),
        else => return err.throwf(.SocketException, "{s}", .{@errorName(e)}),
    };
    const backlog: u31 = @intCast(@max(1, @min(try num.toLong(args[2]), 4096)));
    sys.listen(fd, backlog) catch return err.throwf(.SocketException, "listen failed", .{});
    return num.makeLong(fd);
}

fn sockPort(args: []Value) E!Value {
    try arity(args, 2, "sock-port*");
    const fd = try fdArg(args[0]);
    var sa: posix.sockaddr.storage = undefined;
    var len: posix.socklen_t = @sizeOf(posix.sockaddr.storage);
    const p: *posix.sockaddr = @ptrCast(&sa);
    if (args[1].truthy()) {
        sys.getsockname(fd, p, &len) catch return num.makeLong(-1);
    } else {
        posix.getpeername(fd, p, &len) catch return num.makeLong(-1);
    }
    const a = Address.initPosix(@alignCast(p));
    return num.makeLong(a.getPort());
}

fn sockAccept(args: []Value) E!Value {
    try arity(args, 2, "sock-accept*");
    const fd = try fdArg(args[0]);
    const ms = try msArg(args[1]);
    const linux = std.os.linux;
    if (sys.fcntl(fd, posix.F.GETFL, 0)) |fl| {
        _ = sys.fcntl(fd, posix.F.SETFL, fl | @as(usize, 1 << @bitOffsetOf(posix.O, "NONBLOCK"))) catch {};
    } else |_| {}
    const deadline: i64 = if (ms < 0) -1 else sys.milliTimestamp() + ms;
    while (true) {
        const left: i32 = if (deadline < 0) -1 else @intCast(@max(1, deadline - sys.milliTimestamp()));
        if (!(try waitFd(fd, posix.POLL.IN, left))) return .nil;
        // Raw accept4: std's posix.accept treats EBADF and EINVAL as
        // unreachable, and they are what a ServerSocket closed while waiting
        // gives, which Java reports as a SocketException.
        const rc = linux.accept4(fd, null, null, posix.SOCK.CLOEXEC);
        switch (linux.errno(rc)) {
            .SUCCESS => return num.makeLong(@as(i64, @intCast(rc))),
            .AGAIN, .INTR, .CONNABORTED, .PROTO => {
                if (deadline >= 0 and sys.milliTimestamp() >= deadline) return .nil;
            },
            .BADF, .INVAL, .NOTSOCK => return err.throwf(.SocketException, "Socket closed", .{}),
            else => |e| return err.throwf(.SocketException, "accept failed: {s}", .{@tagName(e)}),
        }
    }
}

fn sockReady(args: []Value) E!Value {
    try arity(args, 3, "sock-ready*");
    const fd = try fdArg(args[0]);
    const ms: i32 = @intCast(@max(-1, @min(try num.toLong(args[2]), std.math.maxInt(i32))));
    return Value.bool_(try waitFd(fd, if (args[1].truthy()) posix.POLL.IN else posix.POLL.OUT, ms));
}

fn tlsHandshake(args: []Value) E!Value {
    try arity(args, 2, "tls-handshake*");
    const port = try num.toLong(args[1]);
    if (port < 0 or port > 65535) return err.throwf(.IllegalArgumentException, "port out of range:{d}", .{port});
    const Job = struct {
        host_buf: [256]u8 = undefined,
        url_buf: [512]u8 = undefined,
        host: []const u8 = "",
        uri: std.Uri = undefined,
        fail: ?anyerror = null,
        fn run(j: *@This()) void {
            const c = theClient();
            const conn = connect(c, j.uri, j.host) catch |e| {
                j.fail = e;
                return;
            };
            c.connection_pool.release(conn, c.io);
        }
    };
    var j: Job = .{};
    const host = try strArg(args[0], "host");
    if (host.len > j.host_buf.len) return err.throwf(.IllegalArgumentException, "host too long", .{});
    @memcpy(j.host_buf[0..host.len], host);
    j.host = j.host_buf[0..host.len];
    const url = std.fmt.bufPrint(&j.url_buf, "https://{s}:{d}/", .{ j.host, port }) catch return err.throwf(.IllegalArgumentException, "host too long", .{});
    j.uri = std.Uri.parse(url) catch return err.throwf(.IllegalArgumentException, "invalid host: {s}", .{j.host});
    try offThread(Job.run, &j, null);
    if (j.fail) |e| return netError(e, j.host);
    return .true;
}

pub const entries = [_]Entry{
    .{ .name = "tls-handshake*", .f = tlsHandshake, .internal = true },
    .{ .name = "sock-connect*", .f = sockConnect, .internal = true },
    .{ .name = "sock-read*", .f = sockRead, .internal = true },
    .{ .name = "sock-write*", .f = sockWrite, .internal = true },
    .{ .name = "sock-close*", .f = sockClose, .internal = true },
    .{ .name = "sock-listen*", .f = sockListen, .internal = true },
    .{ .name = "sock-listen-unix*", .f = sockListenUnix, .internal = true },
    .{ .name = "sock-connect-unix*", .f = sockConnectUnix, .internal = true },
    .{ .name = "sock-port*", .f = sockPort, .internal = true },
    .{ .name = "sock-accept*", .f = sockAccept, .internal = true },
    .{ .name = "sock-ready*", .f = sockReady, .internal = true },
    .{ .name = "http-send*", .f = httpSend, .internal = true },
    .{ .name = "net-resolve*", .f = resolve, .internal = true },
    .{ .name = "net-hostname*", .f = hostname, .internal = true },
};
