//! Thin native Wayland client + SGTG v2 slab & GPU image attachment for Proofroom.
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");
const sgtg2 = @import("sgtg2");
const keymap = @import("keymap.zig");

pub const Config = struct {
    app_id: []const u8 = "proofroom",
    title: []const u8 = "Proofroom",
    width: u32 = 1600,
    height: u32 = 1000,
};

pub const Event = union(enum) {
    close,
    resize: struct { w: u32, h: u32, scale_120: u32 },
    key: struct { keycode: u32, mods: keymap.Mods },
    pointer_press: struct { x: f32, y: f32, button: u32 },
    pointer_scroll: struct { dy: f32 },
};

pub const WaylandClient = struct {
    alloc: std.mem.Allocator,
    fd: i32 = -1,
    sgtg_fd: i32 = -1,
    slab_fd: i32 = -1,
    wake_fd: i32 = -1,
    slab: ?*sgtg2.Sgtg2Slab = null,
    writer: sgtg2.SlabWriter = undefined,
    surface_uid: u64 = 0,

    next_id: u32 = 2,
    registry_id: u32 = 0,
    compositor_id: u32 = 0,
    shm_id: u32 = 0,
    xdg_wm_base_id: u32 = 0,
    seat_id: u32 = 0,
    frac_mgr_id: u32 = 0,
    tag_mgr_id: u32 = 0,

    surface_id: u32 = 0,
    xdg_surface_id: u32 = 0,
    toplevel_id: u32 = 0,
    frac_scale_id: u32 = 0,
    keyboard_id: u32 = 0,
    pointer_id: u32 = 0,

    shm_fd: i32 = -1,
    shm_pool_id: u32 = 0,
    shm_buf_id: u32 = 0,

    width: u32 = 1600,
    height: u32 = 1000,
    scale_120: u32 = 192,
    configured: bool = false,
    sgtg_attached: bool = false,
    mods: keymap.Mods = .{},
    ptr_x: f32 = 0,
    ptr_y: f32 = 0,

    rx_buf: [65536]u8 = undefined,
    rx_len: usize = 0,
    rx_fds: [32]i32 = @splat(-1),
    rx_fd_head: usize = 0,
    rx_fd_tail: usize = 0,

    events: std.ArrayList(Event) = .empty,

    pub fn init(alloc: std.mem.Allocator, cfg: Config) !WaylandClient {
        var self: WaylandClient = .{
            .alloc = alloc,
            .width = cfg.width,
            .height = cfg.height,
        };
        const xdg = sys.getenv("XDG_RUNTIME_DIR") orelse "/tmp";
        const disp = sys.getenv("WAYLAND_DISPLAY") orelse "wayland-0";
        var path_buf: [256]u8 = undefined;
        const sock_path = if (disp.len > 0 and disp[0] == '/')
            disp
        else
            try std.fmt.bufPrint(&path_buf, "{s}/{s}", .{ xdg, disp });

        self.fd = connectUnix(sock_path) orelse return error.WaylandConnectFailed;
        errdefer self.deinit();

        self.registry_id = self.allocId();
        self.sendWords(1, 1, &.{self.registry_id});
        const cb1 = self.allocId();
        self.sendWords(1, 0, &.{cb1});

        var rounds: usize = 0;
        while (rounds < 20 and (self.compositor_id == 0 or self.xdg_wm_base_id == 0)) : (rounds += 1) {
            try self.pollAndRead(50);
        }
        if (self.compositor_id == 0 or self.xdg_wm_base_id == 0) return error.WaylandGlobalsMissing;

        if (self.shm_id != 0) self.initDummyShm();

        self.surface_id = self.allocId();
        self.xdg_surface_id = self.allocId();
        self.toplevel_id = self.allocId();
        self.sendWords(self.compositor_id, 0, &.{self.surface_id});
        self.sendWords(self.xdg_wm_base_id, 2, &.{ self.xdg_surface_id, self.surface_id });
        self.sendWords(self.xdg_surface_id, 1, &.{self.toplevel_id});

        if (self.frac_mgr_id != 0) {
            self.frac_scale_id = self.allocId();
            self.sendWords(self.frac_mgr_id, 1, &.{ self.frac_scale_id, self.surface_id });
        }
        self.sendObjString(self.toplevel_id, 3, cfg.app_id);
        self.sendObjString(self.toplevel_id, 2, cfg.title);

        const pid: u64 = @intCast(@max(linux.getpid(), 1));
        self.surface_uid = 0x50524F4F_00000000 | pid;
        if (self.tag_mgr_id != 0) {
            var tag_buf: [48]u8 = undefined;
            const tag = std.fmt.bufPrint(&tag_buf, "{s}-{d}", .{ cfg.app_id, pid }) catch cfg.app_id;
            self.sendObjU32String(self.tag_mgr_id, 1, self.toplevel_id, tag);
        }
        self.sendWords(self.surface_id, 6, &.{});

        try self.initSgtg2(xdg, disp, pid, cfg.app_id);
        return self;
    }

    pub fn deinit(self: *WaylandClient) void {
        if (self.slab) |s| sgtg2.munmapSlab(s);
        if (self.slab_fd >= 0) _ = linux.close(self.slab_fd);
        if (self.wake_fd >= 0) _ = linux.close(self.wake_fd);
        if (self.sgtg_fd >= 0) _ = linux.close(self.sgtg_fd);
        if (self.shm_fd >= 0) _ = linux.close(self.shm_fd);
        if (self.fd >= 0) _ = linux.close(self.fd);
        while (self.rx_fd_head != self.rx_fd_tail) {
            const fd = self.rx_fds[self.rx_fd_head];
            if (fd >= 0) _ = linux.close(fd);
            self.rx_fd_head = (self.rx_fd_head + 1) % self.rx_fds.len;
        }
        self.events.deinit(self.alloc);
    }

    fn initSgtg2(self: *WaylandClient, xdg: []const u8, disp: []const u8, pid: u64, app_id: []const u8) !void {
        self.slab_fd = try sgtg2.createSealedMemfd("proofroom-sgtg2", @sizeOf(sgtg2.Sgtg2Slab));
        self.wake_fd = try sgtg2.createWakeEventfd();
        self.slab = try sgtg2.mmapSlabReadWrite(self.slab_fd);
        self.writer = sgtg2.SlabWriter.init(self.slab.?, self.surface_uid);

        var pbuf: [256]u8 = undefined;
        const sgtg_path = if (sys.getenv("SGTG2_SOCKET")) |s|
            s
        else
            std.fmt.bufPrint(&pbuf, "{s}/segel-sgtg2-{s}.sock", .{ xdg, disp }) catch "";

        if (sgtg_path.len > 0) {
            if (connectUnix(sgtg_path)) |sfd| {
                self.sgtg_fd = sfd;
                var payload: sgtg2.AttachSurfacePayload = .{
                    .surface_id = self.surface_uid,
                    .wl_surface_id = self.surface_id,
                    .flags = 0,
                };
                const tag = std.fmt.bufPrint(&payload.tag, "{s}-{d}", .{ app_id, pid }) catch app_id;
                if (tag.len < payload.tag.len) payload.tag[tag.len] = 0;
                const hdr: sgtg2.MsgHeader = .{
                    .opcode = @intFromEnum(sgtg2.KajOp.attach_surface),
                    .payload_len = @sizeOf(sgtg2.AttachSurfacePayload),
                };
                const fds = [_]i32{ self.slab_fd, self.wake_fd };
                sgtg2.sendMsgWithFds(self.sgtg_fd, hdr, std.mem.asBytes(&payload), &fds) catch {};
                self.sgtg_attached = true;
            }
        }
    }

    /// Upload an RGBA8888 texture to segel for inline GPU image rendering (`sgtg2.ImagePlacement`).
    pub fn attachImage(self: *WaylandClient, image_id: u32, w: u32, h: u32, rgba: []const u8) bool {
        if (self.sgtg_fd < 0 or w == 0 or h == 0) return false;
        const stride = w * 4;
        const need = @as(usize, stride) * @as(usize, h);
        if (rgba.len < need) return false;
        const mfd = sgtg2.createSealedMemfd("proofroom-img", need) catch return false;
        defer _ = linux.close(mfd);
        var off: usize = 0;
        while (off < need) {
            const rc = linux.pwrite(mfd, rgba[off..].ptr, need - off, @intCast(off));
            if (@as(isize, @bitCast(rc)) <= 0) return false;
            off += rc;
        }
        const payload: sgtg2.AttachImagePayload = .{
            .surface_id = self.surface_uid,
            .image_id = image_id,
            .width = w,
            .height = h,
            .stride = stride,
            .fmt = @intFromEnum(sgtg2.ImagePixelFmt.rgba8888),
            .kind = @intFromEnum(sgtg2.ImageFdKind.memfd),
        };
        const hdr: sgtg2.MsgHeader = .{
            .opcode = @intFromEnum(sgtg2.KajOp.attach_image),
            .payload_len = @sizeOf(sgtg2.AttachImagePayload),
        };
        const fds = [_]i32{mfd};
        sgtg2.sendMsgWithFds(self.sgtg_fd, hdr, std.mem.asBytes(&payload), &fds) catch return false;
        return true;
    }

    pub fn setTitle(self: *WaylandClient, title: []const u8) void {
        if (self.fd < 0 or self.toplevel_id == 0) return;
        self.sendObjString(self.toplevel_id, 2, title);
    }

    pub fn signalFrame(self: *WaylandClient) void {
        if (self.wake_fd >= 0) {
            const v: u64 = 1;
            _ = linux.write(self.wake_fd, std.mem.asBytes(&v).ptr, 8);
        }
    }

    pub fn pollAndRead(self: *WaylandClient, timeout_ms: i32) !void {
        var pfds = [_]std.posix.pollfd{.{ .fd = self.fd, .events = std.posix.POLL.IN, .revents = 0 }};
        const n = sys.poll(&pfds, timeout_ms) catch return;
        if (n == 0 or (pfds[0].revents & std.posix.POLL.IN) == 0) return;

        var ctrl: [256]u8 align(@alignOf(usize)) = @splat(0);
        var iov = [_]std.posix.iovec{.{
            .base = self.rx_buf[self.rx_len..].ptr,
            .len = self.rx_buf.len - self.rx_len,
        }};
        var msg: linux.msghdr = .{
            .name = null,
            .namelen = 0,
            .iov = &iov,
            .iovlen = 1,
            .control = &ctrl,
            .controllen = ctrl.len,
            .flags = 0,
        };
        const rc = linux.recvmsg(self.fd, &msg, linux.MSG.DONTWAIT | linux.MSG.CMSG_CLOEXEC);
        if (linux.errno(rc) != .SUCCESS) return;
        if (rc == 0) {
            try self.events.append(self.alloc, .close);
            return;
        }
        self.rx_len += rc;
        self.extractControlFds(ctrl[0..msg.controllen]);
        try self.processRx();
    }

    fn extractControlFds(self: *WaylandClient, ctrl: []const u8) void {
        const CmsgHdr = extern struct { len: usize, level: i32, type: i32 };
        var off: usize = 0;
        while (off + @sizeOf(CmsgHdr) <= ctrl.len) {
            const hdr: *const CmsgHdr = @ptrCast(@alignCast(&ctrl[off]));
            if (hdr.len < @sizeOf(CmsgHdr) or off + hdr.len > ctrl.len) break;
            if (hdr.level == linux.SOL.SOCKET and hdr.type == 1) {
                const data_off = off + std.mem.alignForward(usize, @sizeOf(CmsgHdr), @alignOf(usize));
                var p = data_off;
                while (p + 4 <= off + hdr.len) : (p += 4) {
                    const fd = std.mem.readInt(i32, ctrl[p..][0..4], .little);
                    const next = (self.rx_fd_tail + 1) % self.rx_fds.len;
                    if (next != self.rx_fd_head) {
                        self.rx_fds[self.rx_fd_tail] = fd;
                        self.rx_fd_tail = next;
                    } else {
                        _ = linux.close(fd);
                    }
                }
            }
            off += std.mem.alignForward(usize, hdr.len, @alignOf(usize));
        }
    }

    fn takeRxFd(self: *WaylandClient) ?i32 {
        if (self.rx_fd_head == self.rx_fd_tail) return null;
        const fd = self.rx_fds[self.rx_fd_head];
        self.rx_fds[self.rx_fd_head] = -1;
        self.rx_fd_head = (self.rx_fd_head + 1) % self.rx_fds.len;
        return fd;
    }

    fn processRx(self: *WaylandClient) !void {
        var off: usize = 0;
        while (off + 8 <= self.rx_len) {
            const obj = std.mem.readInt(u32, self.rx_buf[off..][0..4], .little);
            const w1 = std.mem.readInt(u32, self.rx_buf[off + 4 ..][0..4], .little);
            const opcode: u16 = @truncate(w1 & 0xFFFF);
            const size: usize = w1 >> 16;
            if (size < 8 or off + size > self.rx_len) break;
            const body = self.rx_buf[off + 8 .. off + size];
            try self.handleMsg(obj, opcode, body);
            off += size;
        }
        if (off > 0) {
            const rem = self.rx_len - off;
            if (rem > 0) std.mem.copyForwards(u8, self.rx_buf[0..rem], self.rx_buf[off..self.rx_len]);
            self.rx_len = rem;
        }
    }

    fn handleMsg(self: *WaylandClient, obj: u32, opcode: u16, body: []const u8) !void {
        if (obj == self.registry_id and opcode == 0) {
            const name = readU32(body, 0) orelse return;
            const iface = readStr(body, 4) orelse return;
            const iface_end = 4 + 4 + std.mem.alignForward(usize, iface.len + 1, 4);
            const ver = readU32(body, iface_end) orelse return;
            if (std.mem.eql(u8, iface, "wl_compositor") and self.compositor_id == 0) {
                self.compositor_id = self.bindGlobal(name, iface, @min(ver, 6));
            } else if (std.mem.eql(u8, iface, "wl_shm") and self.shm_id == 0) {
                self.shm_id = self.bindGlobal(name, iface, 1);
            } else if (std.mem.eql(u8, iface, "xdg_wm_base") and self.xdg_wm_base_id == 0) {
                self.xdg_wm_base_id = self.bindGlobal(name, iface, @min(ver, 6));
            } else if (std.mem.eql(u8, iface, "wl_seat") and self.seat_id == 0) {
                self.seat_id = self.bindGlobal(name, iface, @min(ver, 7));
            } else if (std.mem.eql(u8, iface, "wp_fractional_scale_manager_v1") and self.frac_mgr_id == 0) {
                self.frac_mgr_id = self.bindGlobal(name, iface, 1);
            } else if (std.mem.eql(u8, iface, "xdg_toplevel_tag_manager_v1") and self.tag_mgr_id == 0) {
                self.tag_mgr_id = self.bindGlobal(name, iface, 1);
            }
            return;
        }
        if (obj == self.xdg_wm_base_id and opcode == 0) {
            const serial = readU32(body, 0) orelse return;
            self.sendWords(self.xdg_wm_base_id, 3, &.{serial});
            return;
        }
        if (obj == self.xdg_surface_id and opcode == 0) {
            const serial = readU32(body, 0) orelse return;
            self.sendWords(self.xdg_surface_id, 4, &.{serial});
            if (!self.configured and self.shm_buf_id != 0) {
                self.configured = true;
                self.sendWords(self.surface_id, 1, &.{ self.shm_buf_id, 0, 0 });
                self.sendWords(self.surface_id, 6, &.{});
            }
            try self.events.append(self.alloc, .{ .resize = .{ .w = self.width, .h = self.height, .scale_120 = self.scale_120 } });
            return;
        }
        if (obj == self.toplevel_id) {
            if (opcode == 0) {
                const w = readI32(body, 0) orelse return;
                const h = readI32(body, 4) orelse return;
                if (w > 0) self.width = @intCast(w);
                if (h > 0) self.height = @intCast(h);
            } else if (opcode == 1) {
                try self.events.append(self.alloc, .close);
            }
            return;
        }
        if (obj == self.frac_scale_id and self.frac_scale_id != 0 and opcode == 0) {
            const s = readU32(body, 0) orelse return;
            if (s > 0) {
                self.scale_120 = s;
                try self.events.append(self.alloc, .{ .resize = .{ .w = self.width, .h = self.height, .scale_120 = self.scale_120 } });
            }
            return;
        }
        if (obj == self.seat_id and opcode == 0) {
            const caps = readU32(body, 0) orelse return;
            if ((caps & 1) != 0 and self.pointer_id == 0) {
                self.pointer_id = self.allocId();
                self.sendWords(self.seat_id, 0, &.{self.pointer_id});
            }
            if ((caps & 2) != 0 and self.keyboard_id == 0) {
                self.keyboard_id = self.allocId();
                self.sendWords(self.seat_id, 1, &.{self.keyboard_id});
            }
            return;
        }
        if (obj == self.keyboard_id and self.keyboard_id != 0) {
            switch (opcode) {
                0 => {
                    if (self.takeRxFd()) |kfd| _ = linux.close(kfd);
                },
                3 => {
                    const kc = readU32(body, 8) orelse return;
                    const st = readU32(body, 12) orelse return;
                    if (st == 1) {
                        try self.events.append(self.alloc, .{ .key = .{ .keycode = kc, .mods = self.mods } });
                    }
                },
                4 => {
                    const dep = readU32(body, 4) orelse return;
                    const lock = readU32(body, 12) orelse return;
                    self.mods.shift = (dep & 1) != 0;
                    self.mods.caps = (lock & 2) != 0;
                    self.mods.ctrl = (dep & 4) != 0;
                    self.mods.alt = (dep & 8) != 0;
                    self.mods.super = (dep & 64) != 0;
                },
                else => {},
            }
            return;
        }
        if (obj == self.pointer_id and self.pointer_id != 0) {
            switch (opcode) {
                0 => {
                    self.ptr_x = readFixed(body, 8);
                    self.ptr_y = readFixed(body, 12);
                },
                2 => {
                    self.ptr_x = readFixed(body, 4);
                    self.ptr_y = readFixed(body, 8);
                },
                3 => {
                    const button = readU32(body, 8) orelse return;
                    const state = readU32(body, 12) orelse return;
                    if (state == 1) {
                        try self.events.append(self.alloc, .{ .pointer_press = .{
                            .x = self.ptr_x,
                            .y = self.ptr_y,
                            .button = button,
                        } });
                    }
                },
                4 => {
                    const axis = readU32(body, 4) orelse return;
                    if (axis == 0) {
                        const val = readFixed(body, 8);
                        try self.events.append(self.alloc, .{ .pointer_scroll = .{ .dy = val } });
                    }
                },
                else => {},
            }
            return;
        }
    }

    fn initDummyShm(self: *WaylandClient) void {
        const fd_rc = linux.memfd_create("proofroom-shm-1x1", linux.MFD.CLOEXEC);
        if (@as(isize, @bitCast(fd_rc)) < 0) return;
        self.shm_fd = @intCast(fd_rc);
        _ = linux.ftruncate(self.shm_fd, 4);
        const px: u32 = 0xFF11111B;
        _ = linux.pwrite(self.shm_fd, std.mem.asBytes(&px).ptr, 4, 0);
        self.shm_pool_id = self.allocId();
        self.sendWordsWithFd(self.shm_id, 0, &.{ self.shm_pool_id, 4 }, self.shm_fd);
        self.shm_buf_id = self.allocId();
        self.sendWords(self.shm_pool_id, 0, &.{ self.shm_buf_id, 0, 1, 1, 4, 0 });
    }

    fn allocId(self: *WaylandClient) u32 {
        const id = self.next_id;
        self.next_id += 1;
        return id;
    }

    fn bindGlobal(self: *WaylandClient, name: u32, iface: []const u8, ver: u32) u32 {
        const new_id = self.allocId();
        var buf: [256]u8 = undefined;
        var pos: usize = 8;
        putU32(&buf, &pos, name);
        putStr(&buf, &pos, iface);
        putU32(&buf, &pos, ver);
        putU32(&buf, &pos, new_id);
        writeHdr(&buf, self.registry_id, 0, pos);
        self.writeRaw(buf[0..pos], null);
        return new_id;
    }

    fn sendWords(self: *WaylandClient, obj: u32, op: u16, words: []const u32) void {
        var buf: [128]u8 = undefined;
        var pos: usize = 8;
        for (words) |w| putU32(&buf, &pos, w);
        writeHdr(&buf, obj, op, pos);
        self.writeRaw(buf[0..pos], null);
    }

    fn sendWordsWithFd(self: *WaylandClient, obj: u32, op: u16, words: []const u32, fd: i32) void {
        var buf: [128]u8 = undefined;
        var pos: usize = 8;
        for (words) |w| putU32(&buf, &pos, w);
        writeHdr(&buf, obj, op, pos);
        self.writeRaw(buf[0..pos], fd);
    }

    fn sendObjString(self: *WaylandClient, obj: u32, op: u16, s: []const u8) void {
        var buf: [512]u8 = undefined;
        var pos: usize = 8;
        putStr(&buf, &pos, s);
        writeHdr(&buf, obj, op, pos);
        self.writeRaw(buf[0..pos], null);
    }

    fn sendObjU32String(self: *WaylandClient, obj: u32, op: u16, val: u32, s: []const u8) void {
        var buf: [512]u8 = undefined;
        var pos: usize = 8;
        putU32(&buf, &pos, val);
        putStr(&buf, &pos, s);
        writeHdr(&buf, obj, op, pos);
        self.writeRaw(buf[0..pos], null);
    }

    fn writeRaw(self: *WaylandClient, data: []const u8, fd_opt: ?i32) void {
        if (self.fd < 0) return;
        if (fd_opt) |sfd| {
            const CmsgHdr = extern struct { len: usize, level: i32, type: i32 };
            const hdr_len = std.mem.alignForward(usize, @sizeOf(CmsgHdr), @alignOf(usize));
            var ctrl: [64]u8 align(@alignOf(usize)) = @splat(0);
            const ch: *CmsgHdr = @ptrCast(@alignCast(&ctrl[0]));
            ch.* = .{ .len = hdr_len + 4, .level = linux.SOL.SOCKET, .type = 1 };
            std.mem.writeInt(i32, ctrl[hdr_len..][0..4], sfd, .little);
            var iov = [_]std.posix.iovec_const{.{ .base = data.ptr, .len = data.len }};
            const msg: linux.msghdr_const = .{
                .name = null,
                .namelen = 0,
                .iov = &iov,
                .iovlen = 1,
                .control = &ctrl,
                .controllen = std.mem.alignForward(usize, hdr_len + 4, @alignOf(usize)),
                .flags = 0,
            };
            _ = linux.sendmsg(self.fd, &msg, linux.MSG.NOSIGNAL);
        } else {
            _ = linux.sendto(self.fd, data.ptr, data.len, linux.MSG.NOSIGNAL, null, 0);
        }
    }
};

fn connectUnix(path: []const u8) ?i32 {
    const rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0);
    if (@as(isize, @bitCast(rc)) < 0) return null;
    const fd: i32 = @intCast(rc);
    var addr: linux.sockaddr.un = .{ .family = linux.AF.UNIX, .path = @splat(0) };
    if (path.len >= addr.path.len) {
        _ = linux.close(fd);
        return null;
    }
    @memcpy(addr.path[0..path.len], path);
    if (@as(isize, @bitCast(linux.connect(fd, @ptrCast(&addr), @sizeOf(linux.sockaddr.un)))) < 0) {
        _ = linux.close(fd);
        return null;
    }
    return fd;
}

fn writeHdr(buf: []u8, obj: u32, op: u16, size: usize) void {
    std.mem.writeInt(u32, buf[0..4], obj, .little);
    const w1: u32 = (@as(u32, @intCast(size)) << 16) | @as(u32, op);
    std.mem.writeInt(u32, buf[4..8], w1, .little);
}

fn putU32(buf: []u8, pos: *usize, v: u32) void {
    if (pos.* + 4 > buf.len) return;
    std.mem.writeInt(u32, buf[pos.*..][0..4], v, .little);
    pos.* += 4;
}

fn putStr(buf: []u8, pos: *usize, s: []const u8) void {
    const slen: u32 = @intCast(s.len + 1);
    const padded = std.mem.alignForward(usize, slen, 4);
    if (pos.* + 4 + padded > buf.len) return;
    putU32(buf, pos, slen);
    @memset(buf[pos.* .. pos.* + padded], 0);
    @memcpy(buf[pos.* .. pos.* + s.len], s);
    pos.* += padded;
}

fn readU32(b: []const u8, off: usize) ?u32 {
    if (off + 4 > b.len) return null;
    return std.mem.readInt(u32, b[off..][0..4], .little);
}

fn readI32(b: []const u8, off: usize) ?i32 {
    if (off + 4 > b.len) return null;
    return std.mem.readInt(i32, b[off..][0..4], .little);
}

fn readFixed(b: []const u8, off: usize) f32 {
    const v = readI32(b, off) orelse return 0;
    return @as(f32, @floatFromInt(v)) / 256.0;
}

fn readStr(b: []const u8, off: usize) ?[]const u8 {
    const slen = readU32(b, off) orelse return null;
    if (slen == 0 or off + 4 + slen > b.len) return null;
    return b[off + 4 .. off + 4 + slen - 1];
}
