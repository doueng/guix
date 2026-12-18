//! biogate — Root-owned Touch ID & WebAuthn capability minter.
//!
//! Mints single-use 192-byte Ed25519 CapTokenV1 capabilities bound via
//! SO_PEERPIDFD to (uid, pid, pid_starttime, exe_sha256, action_id, args_sha256).
//! Backends: direct /dev/sep-bio (Aurora ABI v5), iPhone WebAuthn (:8444),
//! password fallback, and mock-sensor for test-display verification.
const std = @import("std");
const linux = std.os.linux;
const cap = @import("cap.zig");
const sep_bio = @import("sep_bio.zig");
const webauthn = @import("webauthn.zig");
const policy = @import("cap_policy_malm.zig");

const trust_words = [_][]const u8{
    "amber",  "anchor", "birch",  "cedar",  "cinder", "cobalt", "copper", "coral",
    "drift",  "ember",  "falcon", "fjord",  "flint",  "garnet", "glade",  "granite",
    "harbor", "hazel",  "indigo", "jasper", "kelp",   "larch",  "lichen", "linden",
    "maple",  "meadow", "nickel", "ochre",  "osprey", "pebble", "quartz", "summit",
};

const DaemonConfig = struct {
    run_dir: []const u8 = "/run/biogate",
    uid: u32 = 1000,
    sep_device: [:0]const u8 = "/dev/sep-bio",
    sep_rearm: [:0]const u8 = "/dev/sep-bio-rearm",
    mock_sensor: ?[:0]const u8 = null,
    sao_exe_sha256: ?[32]u8 = null,
    webauthn_port: u16 = 0, // e.g. 8767 for Tailscale Serve :8444
    timeout_ms: u64 = 15000,
    boot_pw_cleared: bool = false,
};

fn logMsg(comptime fmt: []const u8, args: anytype) void {
    var buf: [512]u8 = undefined;
    const line = std.fmt.bufPrint(&buf, "biogate: " ++ fmt ++ "\n", args) catch return;
    _ = linux.write(2, line.ptr, line.len);
}

fn writeAll(fd: i32, data: []const u8) bool {
    var off: usize = 0;
    while (off < data.len) {
        const rc = linux.write(fd, data[off..].ptr, data.len - off);
        if (!cap.ok(rc) or rc == 0) return false;
        off += rc;
    }
    return true;
}

fn readLine(fd: i32, buf: []u8) ?[]const u8 {
    var n: usize = 0;
    while (n < buf.len) {
        const rc = linux.read(fd, buf[n..].ptr, buf.len - n);
        if (!cap.ok(rc)) return null;
        if (rc == 0) break;
        n += rc;
        if (std.mem.indexOfScalar(u8, buf[0..n], '\n')) |nl| {
            return std.mem.trimEnd(u8, buf[0..nl], "\r");
        }
    }
    if (n == 0) return null;
    return std.mem.trimEnd(u8, buf[0..n], "\r\n");
}

fn makeUnixListener(path: [*:0]const u8, mode: linux.mode_t) !i32 {
    const s_rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC | linux.SOCK.NONBLOCK, 0);
    if (!cap.ok(s_rc)) return error.SocketFailed;
    const s: i32 = @intCast(s_rc);
    errdefer _ = linux.close(s);

    var addr = linux.sockaddr.un{ .path = @splat(0) };
    const plen = std.mem.len(path);
    if (plen >= addr.path.len) return error.PathTooLong;
    @memcpy(addr.path[0..plen], path[0..plen]);
    _ = linux.unlink(path);
    if (!cap.ok(linux.bind(s, @ptrCast(&addr), @sizeOf(linux.sockaddr.un)))) return error.BindFailed;
    if (!cap.ok(linux.listen(s, 16))) return error.ListenFailed;
    _ = linux.chmod(path, mode);
    return s;
}

fn makeTcpLoopbackListener(port: u16) !i32 {
    const s_rc = linux.socket(linux.AF.INET, linux.SOCK.STREAM | linux.SOCK.CLOEXEC | linux.SOCK.NONBLOCK, 0);
    if (!cap.ok(s_rc)) return error.SocketFailed;
    const s: i32 = @intCast(s_rc);
    errdefer _ = linux.close(s);

    const one: i32 = 1;
    _ = linux.setsockopt(s, linux.SOL.SOCKET, linux.SO.REUSEADDR, @ptrCast(&one), @sizeOf(i32));
    var addr = linux.sockaddr.in{
        .port = std.mem.nativeToBig(u16, port),
        .addr = std.mem.nativeToBig(u32, 0x7f000001), // 127.0.0.1
    };
    if (!cap.ok(linux.bind(s, @ptrCast(&addr), @sizeOf(linux.sockaddr.in)))) return error.BindFailed;
    if (!cap.ok(linux.listen(s, 8))) return error.ListenFailed;
    return s;
}

fn writeAtomicFile(dir: []const u8, name: []const u8, content: []const u8, mode: linux.mode_t) !void {
    var tmp_buf: [512]u8 = undefined;
    var dst_buf: [512]u8 = undefined;
    const tmp = try std.fmt.bufPrintSentinel(&tmp_buf, "{s}/.{s}.tmp", .{ dir, name }, 0);
    const dst = try std.fmt.bufPrintSentinel(&dst_buf, "{s}/{s}", .{ dir, name }, 0);

    const rc = linux.open(tmp, .{ .ACCMODE = .WRONLY, .CREAT = true, .TRUNC = true, .CLOEXEC = true }, mode);
    if (!cap.ok(rc)) return error.OpenFailed;
    const fd: i32 = @intCast(rc);
    const wrote = writeAll(fd, content);
    _ = linux.fchmod(fd, mode);
    _ = linux.close(fd);
    if (!wrote) {
        _ = linux.unlink(tmp);
        return error.WriteFailed;
    }
    if (!cap.ok(linux.rename(tmp, dst))) {
        _ = linux.unlink(tmp);
        return error.RenameFailed;
    }
}

fn generateTrustPhrase(out: *[48]u8) []const u8 {
    var rnd: [2]u8 = .{ 0, 0 };
    cap.fillRandom(&rnd) catch {};
    const w1 = trust_words[rnd[0] % trust_words.len];
    const w2 = trust_words[rnd[1] % trust_words.len];
    return std.fmt.bufPrint(out, "{s}-{s}", .{ w1, w2 }) catch "amber-cedar";
}

/// Format structured human-readable action summary (never freeform caller prose).
fn formatActionSummary(action: cap.ActionId, args: []const u8, out: []u8) []const u8 {
    const safe_len = @min(args.len, 64);
    var clean: [64]u8 = undefined;
    for (args[0..safe_len], 0..) |ch, i| {
        clean[i] = if (ch >= 0x20 and ch <= 0x7e and ch != '\n' and ch != '\r') ch else '?';
    }
    const arg_view = clean[0..safe_len];
    return switch (action) {
        .root_reboot => std.fmt.bufPrint(out, "Reboot laptop and arm auto-login", .{}) catch "reboot",
        .root_system_switch => std.fmt.bufPrint(out, "Switch Guix system to {s}", .{arg_view}) catch "system switch",
        .root_firewall_apply => std.fmt.bufPrint(out, "Apply iptables firewall ({s})", .{arg_view}) catch "firewall",
        .root_herd_op => std.fmt.bufPrint(out, "Shepherd service op: {s}", .{arg_view}) catch "herd op",
        .root_roder_grab => std.fmt.bufPrint(out, "Roder input grab: {s}", .{arg_view}) catch "roder grab",
        .root_log_read => std.fmt.bufPrint(out, "Read root log: {s}", .{arg_view}) catch "log read",
        .segel_unlock => std.fmt.bufPrint(out, "Unlock desktop session", .{}) catch "unlock",
        .varv_vcs_push => std.fmt.bufPrint(out, "varv VCS push: {s}", .{arg_view}) catch "vcs push",
        .varv_local_access => std.fmt.bufPrint(out, "varv local/ secret access: {s}", .{arg_view}) catch "local access",
        .varv_net_egress => std.fmt.bufPrint(out, "varv network egress: {s}", .{arg_view}) catch "net egress",
        .varv_budget_override => std.fmt.bufPrint(out, "varv budget override: {s}", .{arg_view}) catch "budget",
        .ssh_sign => std.fmt.bufPrint(out, "SSH authentication: {s}", .{arg_view}) catch "ssh sign",
        .jj_commit_sign => std.fmt.bufPrint(out, "Sign jj commit: {s}", .{arg_view}) catch "jj sign",
    };
}

const Daemon = struct {
    cfg: DaemonConfig,
    kp: cap.Ed25519.KeyPair,
    boot_gen: [8]u8,
    trust_phrase_buf: [48]u8 = undefined,
    trust_phrase_len: usize = 0,
    state: policy.BiogateState,
    next_req_id: u64 = 1,
    match_epoch: u64 = 0,
    req_sock: i32 = -1,
    sao_sock: i32 = -1,
    sao_client: i32 = -1,
    http_sock: i32 = -1,

    fn trustPhrase(self: *const Daemon) []const u8 {
        return self.trust_phrase_buf[0..self.trust_phrase_len];
    }

    fn sendSao(self: *Daemon, msg: []const u8) void {
        if (self.sao_client < 0) return;
        if (!writeAll(self.sao_client, msg)) {
            _ = linux.close(self.sao_client);
            self.sao_client = -1;
        }
    }

    fn acceptSaoIfReady(self: *Daemon) void {
        if (self.sao_sock < 0) return;
        const c_rc = linux.accept4(self.sao_sock, null, null, linux.SOCK.CLOEXEC | linux.SOCK.NONBLOCK);
        if (!cap.ok(c_rc)) return;
        const c: i32 = @intCast(c_rc);
        var peer = cap.inspectPeer(c) orelse {
            _ = linux.close(c);
            return;
        };
        defer peer.deinit();
        if (peer.uid != self.cfg.uid and peer.uid != 0) {
            logMsg("refused sao.sock peer uid={d}", .{peer.uid});
            _ = linux.close(c);
            return;
        }
        if (self.cfg.sao_exe_sha256) |expected_exe| {
            if (!std.mem.eql(u8, &peer.exe_sha256, &expected_exe)) {
                logMsg("refused sao.sock peer exe hash mismatch", .{});
                _ = linux.close(c);
                return;
            }
        }
        if (self.sao_client >= 0) _ = linux.close(self.sao_client);
        self.sao_client = c;
        var hello: [128]u8 = undefined;
        const line = std.fmt.bufPrint(&hello, "HELLO {s}\n", .{self.trustPhrase()}) catch return;
        self.sendSao(line);
        logMsg("SAO compositor connected (pid={d})", .{peer.pid});
    }

    /// Query the mock-sensor UNIX socket for deterministic automated tests.
    /// Protocol: biogate sends `PROMPT <req_id> <action> <hash8> <summary>\n`,
    /// mock sensor replies `MATCH\n`, `PW_OK\n`, `FAIL\n`, or `DENY\n`.
    fn awaitMockSensor(self: *Daemon, req_id: u64, action: cap.ActionId, hash8: []const u8, summary: []const u8) ?cap.AuthMethod {
        const sock_path = self.cfg.mock_sensor orelse return null;
        const s_rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0);
        if (!cap.ok(s_rc)) return null;
        const fd: i32 = @intCast(s_rc);
        defer _ = linux.close(fd);

        var addr = linux.sockaddr.un{ .path = @splat(0) };
        const plen = sock_path.len;
        if (plen >= addr.path.len) return null;
        @memcpy(addr.path[0..plen], sock_path);
        if (!cap.ok(linux.connect(fd, @ptrCast(&addr), @sizeOf(linux.sockaddr.un)))) return null;

        const tv = linux.timeval{ .sec = @intCast(@max(self.cfg.timeout_ms / 1000, 1)), .usec = 0 };
        _ = linux.setsockopt(fd, linux.SOL.SOCKET, linux.SO.RCVTIMEO, @ptrCast(&tv), @sizeOf(linux.timeval));

        var req_buf: [256]u8 = undefined;
        const prompt = std.fmt.bufPrint(&req_buf, "PROMPT {d} {s} {s} {s}\n", .{ req_id, action.name(), hash8, summary }) catch return null;
        if (!writeAll(fd, prompt)) return null;

        var reply_buf: [64]u8 = undefined;
        const reply = readLine(fd, &reply_buf) orelse return null;
        // Advance Malm clock to actual CLOCK_BOOTTIME before checking 500ms settle guard!
        const now_ns = cap.boottimeNs();
        if (now_ns > self.state.now_ns) {
            const dt = @min(now_ns - self.state.now_ns, 60_000_000_000);
            policy.advance_clock(&self.state, dt);
        }
        if (std.mem.eql(u8, reply, "MATCH")) {
            // Validate settle-before-arm guard through Malm-verified biometric_match!
            if (!policy.biometric_match(&self.state, @intFromEnum(cap.AuthMethod.touchid_sep))) {
                logMsg("mock MATCH rejected by Malm policy (settle guard or lockout)", .{});
                return null;
            }
            return .mock_test;
        }
        if (std.mem.eql(u8, reply, "PW_OK")) {
            if (!policy.password_ok(&self.state)) return null;
            return .pam_password;
        }
        if (std.mem.eql(u8, reply, "FAIL")) {
            _ = policy.biometric_fail(&self.state);
            return null;
        }
        return null;
    }

    fn handleReqConnection(self: *Daemon, client_fd: i32) void {
        defer _ = linux.close(client_fd);
        const tv = linux.timeval{ .sec = 2, .usec = 0 };
        _ = linux.setsockopt(client_fd, linux.SOL.SOCKET, linux.SO.RCVTIMEO, @ptrCast(&tv), @sizeOf(linux.timeval));

        var peer = cap.inspectPeer(client_fd) orelse {
            _ = writeAll(client_fd, "DENIED peer inspection failed\n");
            return;
        };
        defer peer.deinit();
        if (peer.uid != self.cfg.uid and peer.uid != 0) {
            _ = writeAll(client_fd, "DENIED unauthorized uid\n");
            return;
        }

        var line_buf: [2048]u8 = undefined;
        const line = readLine(client_fd, &line_buf) orelse {
            _ = writeAll(client_fd, "DENIED empty request\n");
            return;
        };
        // Grammar: REQ <action_name> <ttl_s> <args_hex>
        var it = std.mem.tokenizeScalar(u8, line, ' ');
        const verb = it.next() orelse {
            _ = writeAll(client_fd, "DENIED bad grammar\n");
            return;
        };
        if (!std.mem.eql(u8, verb, "REQ")) {
            _ = writeAll(client_fd, "DENIED unknown verb\n");
            return;
        }
        const act_name = it.next() orelse {
            _ = writeAll(client_fd, "DENIED missing action\n");
            return;
        };
        const action = cap.ActionId.fromName(act_name) orelse {
            _ = writeAll(client_fd, "DENIED unknown action\n");
            return;
        };
        const ttl_str = it.next() orelse {
            _ = writeAll(client_fd, "DENIED missing ttl\n");
            return;
        };
        const ttl_s = std.fmt.parseInt(u64, ttl_str, 10) catch {
            _ = writeAll(client_fd, "DENIED bad ttl\n");
            return;
        };
        if (ttl_s == 0 or ttl_s > 15) {
            _ = writeAll(client_fd, "DENIED ttl out of bounds (1..15)\n");
            return;
        }
        const args_hex = it.next() orelse "";
        var args_buf: [1024]u8 = undefined;
        const args_bytes = if (args_hex.len == 0)
            args_buf[0..0]
        else
            cap.decodeHex(args_hex, &args_buf) orelse {
                _ = writeAll(client_fd, "DENIED bad args hex\n");
                return;
            };

        // Sync Malm clock to CLOCK_BOOTTIME and transition SAO via Malm state machine.
        self.state.now_ns = cap.boottimeNs();
        const req_id = self.next_req_id;
        self.next_req_id += 1;
        if (!policy.show_prompt(&self.state, req_id)) {
            _ = writeAll(client_fd, "DENIED sao busy or locked\n");
            return;
        }

        const args_hash = cap.computeArgsHash(action, args_bytes);
        var hash_hex: [64]u8 = undefined;
        _ = cap.encodeHex(&args_hash, &hash_hex);
        const hash8 = hash_hex[0..8];

        var sum_buf: [160]u8 = undefined;
        const summary = formatActionSummary(action, args_bytes, &sum_buf);

        var sao_msg: [320]u8 = undefined;
        if (std.fmt.bufPrint(&sao_msg, "SHOW {d} {s} {s} {s} {s} {s}\n", .{
            req_id, action.name(), action.riskLevel(), hash8, self.trustPhrase(), summary,
        })) |m| {
            self.sendSao(m);
        } else |_| {}

        // Attestation dispatch: mock sensor (testing) -> /dev/sep-bio (physical Mesa).
        var method_opt: ?cap.AuthMethod = null;
        if (self.cfg.mock_sensor != null) {
            method_opt = self.awaitMockSensor(req_id, action, hash8, summary);
        } else if (!sep_bio.isLidClosed()) {
            if (sep_bio.AppleSepDevice.open(self.cfg.sep_device, self.cfg.sep_rearm)) |dev_const| {
                var dev = dev_const;
                defer dev.close();
                var sep_nonce: [sep_bio.SEP_BIO_NONCE_LEN]u8 = undefined;
                cap.fillRandom(&sep_nonce) catch {};
                switch (dev.verifyWithSettleGuard(sep_nonce, self.state.shown_at_ns, self.cfg.timeout_ms)) {
                    .matched => {
                        self.state.now_ns = cap.boottimeNs();
                        if (policy.biometric_match(&self.state, @intFromEnum(cap.AuthMethod.touchid_sep))) {
                            method_opt = .touchid_sep;
                        } else {
                            logMsg("SEP matched but policy rejected (sao_state={d}, boot_pw_cleared={}, locked_out={})", .{
                                self.state.sao_state, self.state.boot_pw_cleared, self.state.locked_out,
                            });
                        }
                    },
                    .locked_out => {
                        self.state.locked_out = true;
                        logMsg("SEP locked out; password re-arm required", .{});
                    },
                    else => {
                        _ = policy.biometric_fail(&self.state);
                    },
                }
            } else |_| {
                logMsg("/dev/sep-bio unavailable for req {d}", .{req_id});
            }
        }

        // Complete settling -> idle so next prompt can run.
        if (self.state.sao_state == policy.sao_prompting or self.state.sao_state == policy.sao_pw_fallback) {
            _ = policy.physical_key(&self.state, 1); // cancel -> settling
        }
        _ = policy.settle_done(&self.state);

        const method = method_opt orelse {
            var res_msg: [96]u8 = undefined;
            if (std.fmt.bufPrint(&res_msg, "RESULT {d} DENIED attestation_failed\n", .{req_id})) |m| self.sendSao(m) else |_| {}
            _ = writeAll(client_fd, "DENIED attestation failed\n");
            return;
        };

        var nonce: [16]u8 = undefined;
        cap.fillRandom(&nonce) catch {
            _ = writeAll(client_fd, "DENIED rng error\n");
            return;
        };
        const issued = cap.boottimeNs();
        self.match_epoch += 1;
        const body = cap.CapTokenBody{
            .auth_method = method,
            .action_id = action,
            .uid = peer.uid,
            .pid = peer.pid,
            .pid_starttime = peer.pid_starttime,
            .issued_mono_ns = issued,
            .expiry_mono_ns = issued + ttl_s * std.time.ns_per_s,
            .sep_match_epoch = self.match_epoch,
            .exe_sha256 = peer.exe_sha256,
            .args_sha256 = args_hash,
            .nonce = nonce,
        };
        const tok = cap.signToken(self.kp, body) catch {
            _ = writeAll(client_fd, "DENIED sign failed\n");
            return;
        };
        var tok_hex: [384]u8 = undefined;
        const hex = cap.encodeHex(&tok.toBytes(), &tok_hex);

        var ok_sao: [96]u8 = undefined;
        if (std.fmt.bufPrint(&ok_sao, "RESULT {d} OK {s}\n", .{ req_id, method.name() })) |m| self.sendSao(m) else |_| {}

        var out_buf: [400]u8 = undefined;
        const resp = std.fmt.bufPrint(&out_buf, "OK {s}\n", .{hex}) catch return;
        _ = writeAll(client_fd, resp);
    }

    fn handleHttpConnection(self: *Daemon, fd: i32) void {
        _ = self;
        defer _ = linux.close(fd);
        var buf: [2048]u8 = undefined;
        const n = linux.read(fd, &buf, buf.len);
        if (!cap.ok(n) or n == 0) return;
        const req = buf[0..n];
        if (std.mem.startsWith(u8, req, "GET /approve/")) {
            var hdr: [256]u8 = undefined;
            const h = std.fmt.bufPrint(&hdr, "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: {d}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n", .{webauthn.approval_page_html.len}) catch return;
            _ = writeAll(fd, h);
            _ = writeAll(fd, webauthn.approval_page_html);
            return;
        }
        if (std.mem.startsWith(u8, req, "GET /health")) {
            const body = "{\"status\":\"ok\"}\n";
            var hdr: [192]u8 = undefined;
            const h = std.fmt.bufPrint(&hdr, "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {d}\r\nConnection: close\r\n\r\n", .{body.len}) catch return;
            _ = writeAll(fd, h);
            _ = writeAll(fd, body);
            return;
        }
        _ = writeAll(fd, "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
    }

    fn run(self: *Daemon) !noreturn {
        const ep_rc = linux.epoll_create1(linux.EPOLL.CLOEXEC);
        if (!cap.ok(ep_rc)) return error.EpollFailed;
        const epfd: i32 = @intCast(ep_rc);

        const addFd = struct {
            fn add(ep: i32, fd: i32, tag: u64) void {
                if (fd < 0) return;
                var ev = linux.epoll_event{ .events = linux.EPOLL.IN, .data = .{ .u64 = tag } };
                _ = linux.epoll_ctl(ep, linux.EPOLL.CTL_ADD, fd, &ev);
            }
        }.add;

        addFd(epfd, self.req_sock, 1);
        addFd(epfd, self.sao_sock, 2);
        addFd(epfd, self.http_sock, 3);

        var events: [8]linux.epoll_event = undefined;
        while (true) {
            const rc = linux.epoll_wait(epfd, &events, events.len, 250);
            if (!cap.ok(rc)) continue;
            for (events[0..rc]) |ev| {
                switch (ev.data.u64) {
                    1 => {
                        while (true) {
                            const c_rc = linux.accept4(self.req_sock, null, null, linux.SOCK.CLOEXEC);
                            if (!cap.ok(c_rc)) break;
                            self.handleReqConnection(@intCast(c_rc));
                        }
                    },
                    2 => self.acceptSaoIfReady(),
                    3 => {
                        while (true) {
                            const c_rc = linux.accept4(self.http_sock, null, null, linux.SOCK.CLOEXEC);
                            if (!cap.ok(c_rc)) break;
                            self.handleHttpConnection(@intCast(c_rc));
                        }
                    },
                    else => {},
                }
            }
        }
    }
};

fn cmdDaemon(args: []const [:0]const u8) !void {
    var cfg = DaemonConfig{};
    var i: usize = 0;
    while (i < args.len) : (i += 1) {
        const a = args[i];
        if (std.mem.eql(u8, a, "--boot-pw-cleared")) {
            cfg.boot_pw_cleared = true;
            continue;
        }
        if (i + 1 >= args.len) return error.Usage;
        const v = args[i + 1];
        i += 1;
        if (std.mem.eql(u8, a, "--run-dir")) {
            cfg.run_dir = v;
        } else if (std.mem.eql(u8, a, "--uid")) {
            cfg.uid = try std.fmt.parseInt(u32, v, 10);
        } else if (std.mem.eql(u8, a, "--sep-device")) {
            cfg.sep_device = v;
        } else if (std.mem.eql(u8, a, "--sep-rearm")) {
            cfg.sep_rearm = v;
        } else if (std.mem.eql(u8, a, "--mock-sensor")) {
            cfg.mock_sensor = v;
        } else if (std.mem.eql(u8, a, "--webauthn-port")) {
            cfg.webauthn_port = try std.fmt.parseInt(u16, v, 10);
        } else if (std.mem.eql(u8, a, "--timeout-ms")) {
            cfg.timeout_ms = try std.fmt.parseInt(u64, v, 10);
        } else if (std.mem.eql(u8, a, "--sao-exe-sha256")) {
            var h: [32]u8 = undefined;
            if (v.len != 64 or cap.decodeHex(v, &h) == null) return error.Usage;
            cfg.sao_exe_sha256 = h;
        } else return error.Usage;
    }

    // Prevent same-UID ptrace / core dump disclosure of signing key.
    cap.setNonDumpable();

    var dir_z_buf: [512]u8 = undefined;
    const dir_z = try std.fmt.bufPrintSentinel(&dir_z_buf, "{s}", .{cfg.run_dir}, 0);
    _ = linux.mkdir(dir_z, 0o755);

    var seed: [cap.Ed25519.KeyPair.seed_length]u8 = undefined;
    try cap.fillRandom(&seed);
    defer std.crypto.secureZero(u8, &seed);
    var d = Daemon{
        .cfg = cfg,
        .kp = try cap.Ed25519.KeyPair.generateDeterministic(seed),
        .boot_gen = undefined,
        .state = policy.biogate_init(),
    };
    cap.lockSecretMemory(@ptrCast(&d.kp.secret_key), @sizeOf(@TypeOf(d.kp.secret_key)));
    d.state.boot_pw_cleared = cfg.boot_pw_cleared;
    try cap.fillRandom(&d.boot_gen);

    const phrase = generateTrustPhrase(&d.trust_phrase_buf);
    d.trust_phrase_len = phrase.len;

    // Atomically publish Ed25519 public key + boot generation ID (0644).
    var pk_line_buf: [96]u8 = undefined;
    var pk_hex: [64]u8 = undefined;
    var gen_hex: [16]u8 = undefined;
    _ = cap.encodeHex(&d.kp.public_key.toBytes(), &pk_hex);
    _ = cap.encodeHex(&d.boot_gen, &gen_hex);
    const pk_line = try std.fmt.bufPrint(&pk_line_buf, "{s} {s}\n", .{ pk_hex, gen_hex });
    try writeAtomicFile(cfg.run_dir, "pubkey", pk_line, 0o644);

    var req_path_buf: [512]u8 = undefined;
    var sao_path_buf: [512]u8 = undefined;
    const req_path = try std.fmt.bufPrintSentinel(&req_path_buf, "{s}/req.sock", .{cfg.run_dir}, 0);
    const sao_path = try std.fmt.bufPrintSentinel(&sao_path_buf, "{s}/sao.sock", .{cfg.run_dir}, 0);
    d.req_sock = try makeUnixListener(req_path, 0o666);
    d.sao_sock = try makeUnixListener(sao_path, 0o666);
    if (cfg.webauthn_port > 0) {
        d.http_sock = try makeTcpLoopbackListener(cfg.webauthn_port);
        logMsg("WebAuthn approval UI listening on 127.0.0.1:{d} (for Tailscale Serve :8444)", .{cfg.webauthn_port});
    }

    logMsg("ready in {s} (uid={d}, trust_phrase={s})", .{ cfg.run_dir, cfg.uid, d.trustPhrase() });
    try d.run();
}

fn cmdRequest(args: []const [:0]const u8) !void {
    var sock_path: [:0]const u8 = "/run/biogate/req.sock";
    var action_name: ?[]const u8 = null;
    var ttl_s: u64 = 10;
    var payload: []const u8 = "";

    var i: usize = 0;
    while (i < args.len) : (i += 1) {
        if (i + 1 >= args.len) return error.Usage;
        const a = args[i];
        const v = args[i + 1];
        i += 1;
        if (std.mem.eql(u8, a, "--socket")) {
            sock_path = v;
        } else if (std.mem.eql(u8, a, "--action")) {
            action_name = v;
        } else if (std.mem.eql(u8, a, "--ttl")) {
            ttl_s = try std.fmt.parseInt(u64, v, 10);
        } else if (std.mem.eql(u8, a, "--args")) {
            payload = v;
        } else return error.Usage;
    }
    const act = action_name orelse return error.Usage;
    if (cap.ActionId.fromName(act) == null) return error.UnknownAction;

    const s_rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0);
    if (!cap.ok(s_rc)) return error.SocketFailed;
    const fd: i32 = @intCast(s_rc);
    defer _ = linux.close(fd);

    var addr = linux.sockaddr.un{ .path = @splat(0) };
    if (sock_path.len >= addr.path.len) return error.PathTooLong;
    @memcpy(addr.path[0..sock_path.len], sock_path);
    if (!cap.ok(linux.connect(fd, @ptrCast(&addr), @sizeOf(linux.sockaddr.un)))) return error.ConnectFailed;

    var hex_buf: [2048]u8 = undefined;
    const args_hex = cap.encodeHex(payload, &hex_buf);
    var req_buf: [2200]u8 = undefined;
    const req = try std.fmt.bufPrint(&req_buf, "REQ {s} {d} {s}\n", .{ act, ttl_s, args_hex });
    if (!writeAll(fd, req)) return error.WriteFailed;

    var resp_buf: [512]u8 = undefined;
    const resp = readLine(fd, &resp_buf) orelse return error.NoResponse;
    if (std.mem.startsWith(u8, resp, "OK ")) {
        const tok = resp[3..];
        _ = writeAll(1, tok);
        _ = writeAll(1, "\n");
        return;
    }
    logMsg("{s}", .{resp});
    linux.exit_group(1);
}

fn cmdStatus(args: []const [:0]const u8) !void {
    var sep_path: [:0]const u8 = "/dev/sep-bio";
    var rearm_path: [:0]const u8 = "/dev/sep-bio-rearm";
    var run_dir: []const u8 = "/run/biogate";
    var i: usize = 0;
    while (i < args.len) : (i += 1) {
        if (i + 1 >= args.len) return error.Usage;
        const a = args[i];
        const v = args[i + 1];
        i += 1;
        if (std.mem.eql(u8, a, "--sep-device")) sep_path = v else if (std.mem.eql(u8, a, "--sep-rearm")) rearm_path = v else if (std.mem.eql(u8, a, "--run-dir")) run_dir = v else return error.Usage;
    }

    var pk_path_buf: [512]u8 = undefined;
    const pk_path = try std.fmt.bufPrintSentinel(&pk_path_buf, "{s}/pubkey", .{run_dir}, 0);
    const has_pk = cap.loadPubkeyFile(pk_path) != null;

    var out: [512]u8 = undefined;
    if (sep_bio.AppleSepDevice.open(sep_path, rearm_path)) |dev_c| {
        var dev = dev_c;
        defer dev.close();
        const info = dev.getInfo() catch sep_bio.SepBioInfo{};
        const lo = dev.lockoutState() catch sep_bio.SepBioLockout{};
        const s = try std.fmt.bufPrint(&out, "pubkey_ready={}\nlid_closed={}\nsep_device=present\nsep_abi={d}\nsensor_present={d}\nenrolled={d}/{d}\nlockout_locked={d}\nlockout_failures={d}\n", .{
            has_pk, sep_bio.isLidClosed(), info.version, info.sensor_present, info.enrolled, info.capacity, lo.locked, lo.failures,
        });
        _ = writeAll(1, s);
    } else |_| {
        const s = try std.fmt.bufPrint(&out, "pubkey_ready={}\nlid_closed={}\nsep_device=absent\n", .{
            has_pk, sep_bio.isLidClosed(),
        });
        _ = writeAll(1, s);
    }
}

fn cmdExec(args: []const [:0]const u8) !void {
    var biogate_sock: [:0]const u8 = "/run/biogate/req.sock";
    var target_sock: [:0]const u8 = "/run/cap-execd/socket";
    var action_name: ?[]const u8 = null;
    var ttl_s: u64 = 10;
    var payload: []const u8 = "";

    var i: usize = 0;
    while (i < args.len) : (i += 1) {
        if (i + 1 >= args.len) return error.Usage;
        const a = args[i];
        const v = args[i + 1];
        i += 1;
        if (std.mem.eql(u8, a, "--socket")) biogate_sock = v else if (std.mem.eql(u8, a, "--target")) target_sock = v else if (std.mem.eql(u8, a, "--action")) action_name = v else if (std.mem.eql(u8, a, "--ttl")) ttl_s = try std.fmt.parseInt(u64, v, 10) else if (std.mem.eql(u8, a, "--args")) payload = v else return error.Usage;
    }
    const act = action_name orelse return error.Usage;
    const act_id = cap.ActionId.fromName(act) orelse return error.UnknownAction;

    // 1. Mint CapTokenV1 bound to THIS process's pid + starttime + exe_sha256.
    const s1_rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0);
    if (!cap.ok(s1_rc)) return error.SocketFailed;
    const fd1: i32 = @intCast(s1_rc);
    defer _ = linux.close(fd1);
    var addr1 = linux.sockaddr.un{ .path = @splat(0) };
    if (biogate_sock.len >= addr1.path.len) return error.PathTooLong;
    @memcpy(addr1.path[0..biogate_sock.len], biogate_sock);
    if (!cap.ok(linux.connect(fd1, @ptrCast(&addr1), @sizeOf(linux.sockaddr.un)))) return error.ConnectFailed;

    var hex_buf: [2048]u8 = undefined;
    const args_hex = cap.encodeHex(payload, &hex_buf);
    var req_buf: [2200]u8 = undefined;
    const req = try std.fmt.bufPrint(&req_buf, "REQ {s} {d} {s}\n", .{ act, ttl_s, args_hex });
    if (!writeAll(fd1, req)) return error.WriteFailed;

    var resp_buf: [512]u8 = undefined;
    const resp = readLine(fd1, &resp_buf) orelse return error.NoResponse;
    if (!std.mem.startsWith(u8, resp, "OK ")) {
        logMsg("{s}", .{resp});
        linux.exit_group(1);
    }
    const tok_hex = resp[3..];

    // 2. Immediately redeem the token on cap-execd (or root-helper for root_reboot).
    const s2_rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0);
    if (!cap.ok(s2_rc)) return error.SocketFailed;
    const fd2: i32 = @intCast(s2_rc);
    defer _ = linux.close(fd2);
    var addr2 = linux.sockaddr.un{ .path = @splat(0) };
    if (target_sock.len >= addr2.path.len) return error.PathTooLong;
    @memcpy(addr2.path[0..target_sock.len], target_sock);
    if (!cap.ok(linux.connect(fd2, @ptrCast(&addr2), @sizeOf(linux.sockaddr.un)))) return error.TargetConnectFailed;

    var cmd_buf: [1536]u8 = undefined;
    const cmd_line = if (act_id == .root_reboot and std.mem.indexOf(u8, target_sock, "root-helper") != null)
        try std.fmt.bufPrint(&cmd_buf, "cap {s} reboot\n", .{tok_hex})
    else
        try std.fmt.bufPrint(&cmd_buf, "{s} {s} {s}\n", .{ tok_hex, act, payload });
    if (!writeAll(fd2, cmd_line)) return error.WriteFailed;

    var reply_buf: [256]u8 = undefined;
    const reply = readLine(fd2, &reply_buf) orelse return error.NoTargetResponse;
    _ = writeAll(1, reply);
    _ = writeAll(1, "\n");
    if (!std.mem.eql(u8, reply, "ok")) linux.exit_group(1);
}

fn cmdEnroll(args: []const [:0]const u8) !void {
    var sep_path: [:0]const u8 = "/dev/sep-bio";
    const rearm_path: [:0]const u8 = "/dev/sep-bio-rearm";
    var uid: u32 = 1000;
    var finger: u32 = 7;
    var label: []const u8 = "primary";

    var i: usize = 0;
    while (i < args.len) : (i += 1) {
        if (i + 1 >= args.len) return error.Usage;
        const a = args[i];
        const v = args[i + 1];
        i += 1;
        if (std.mem.eql(u8, a, "--sep-device")) sep_path = v else if (std.mem.eql(u8, a, "--uid")) uid = try std.fmt.parseInt(u32, v, 10) else if (std.mem.eql(u8, a, "--finger")) finger = try std.fmt.parseInt(u32, v, 10) else if (std.mem.eql(u8, a, "--label")) label = v else return error.Usage;
    }

    var dev = try sep_bio.AppleSepDevice.open(sep_path, rearm_path);
    defer dev.close();

    var req = sep_bio.SepBioEnrolStart{ .account_uid = uid, .finger = finger };
    try sep_bio.formatEnrolLabel(finger, label, &req.label);

    // Prepare empty Linux owner context if 0 enrolled identities exist.
    _ = linux.ioctl(dev.bio_fd, sep_bio.IOCTL_PREPARE_ENROL, @intFromPtr(&req));
    const src = linux.ioctl(dev.bio_fd, sep_bio.IOCTL_ENROL_START, @intFromPtr(&req));
    if (!cap.ok(src)) {
        logMsg("SEP_BIO_ENROL_START failed: {s}", .{@tagName(linux.errno(src))});
        return error.EnrolStartFailed;
    }

    logMsg("Touch and lift your finger on the power button repeatedly...", .{});
    var last_stage: u32 = 0xffff_ffff;
    var last_guidance: u32 = 0;
    while (true) {
        var poll: sep_bio.SepBioEnrolPoll = .{};
        const prc = linux.ioctl(dev.bio_fd, sep_bio.IOCTL_ENROL_POLL, @intFromPtr(&poll));
        if (!cap.ok(prc)) {
            dev.cancel();
            return error.EnrolPollFailed;
        }
        if (poll.stage != last_stage) {
            last_stage = poll.stage;
            logMsg("enrol stage {d}/{d} ({d}%)", .{ poll.stage, poll.stages_total, poll.progress_percent });
        }
        if (poll.guidance != last_guidance) {
            last_guidance = poll.guidance;
            if (sep_bio.guidanceText(poll.guidance)) |hint| logMsg("hint: {s}", .{hint});
        }
        if (poll.state == sep_bio.SEP_BIO_STATE_DONE) {
            var uuid_hex: [32]u8 = undefined;
            _ = cap.encodeHex(&poll.uuid, &uuid_hex);
            logMsg("enrolled identity uuid={s}", .{uuid_hex});
            return;
        }
        if (poll.state == sep_bio.SEP_BIO_STATE_FAILED) {
            logMsg("enrollment failed (status={d}, guidance={d})", .{ poll.status, poll.guidance });
            return error.EnrolFailed;
        }
        const ts = linux.timespec{ .sec = 0, .nsec = 50 * std.time.ns_per_ms };
        _ = linux.nanosleep(&ts, null);
    }
}

pub fn main(init: std.process.Init.Minimal) !void {
    var args_buf: [64][:0]const u8 = undefined;
    var argc: usize = 0;
    var it = std.process.Args.Iterator.init(init.args);
    _ = it.skip();
    while (it.next()) |a| {
        if (argc == args_buf.len) return error.Usage;
        args_buf[argc] = a;
        argc += 1;
    }
    if (argc == 0) {
        logMsg("usage: biogate daemon|request|exec|status|enroll [flags]", .{});
        linux.exit_group(2);
    }
    const sub = args_buf[0];
    const rest = args_buf[1..argc];
    const res = if (std.mem.eql(u8, sub, "daemon"))
        cmdDaemon(rest)
    else if (std.mem.eql(u8, sub, "request"))
        cmdRequest(rest)
    else if (std.mem.eql(u8, sub, "exec"))
        cmdExec(rest)
    else if (std.mem.eql(u8, sub, "status"))
        cmdStatus(rest)
    else if (std.mem.eql(u8, sub, "enroll"))
        cmdEnroll(rest)
    else
        error.Usage;

    res catch |e| {
        logMsg("error: {s}", .{@errorName(e)});
        linux.exit_group(1);
    };
}

test "biogate imports all sub-module tests" {
    _ = cap;
    _ = sep_bio;
    _ = webauthn;
}
