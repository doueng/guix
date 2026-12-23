// Deterministic simulation (DST) of j313_sched's enqueue routing and dispatch
// drain order on the J313 4E + 4P topology.
//
// Promise: no runnable task waits longer than the 5 s sched_ext watchdog
// (J313_WATCHDOG_MS), whatever the regime, P-spill flag and CPU affinity mask.
// A breach is what the kernel reports as "runnable task stall" before it ejects
// j313_sched.  A second safety promise keeps the thermal policy: an E-capable
// BATCH_BG task never leaves DSQ_BATCH_BG onto a P-core without P-spill, and an
// E-capable NORMAL task never leaves DSQ_NORMAL onto a P-core in WARM/HOT.
//
// The policy under test is the real one: j313_route.h, compiled from C
// (route_export.c) exactly as j313_sched.bpf.c includes it.  The model keeps
// only the sched_ext semantics the promise depends on:
//   - scx_bpf_dsq_move_to_local takes the first queued task allowed on the CPU,
//     and a pinned-only entry the first one also barred from the other cluster;
//   - a DSQ is starved when its head (scx_bpf_dsq_peek) waited > 250 ms;
//   - an expiring task keeps its CPU when ops.dispatch finds nothing
//     (no SCX_OPS_ENQ_LAST), otherwise it is put back through ops.enqueue;
//   - an idle CPU dispatches only when a wakeup targets it or it is kicked.
// select_cpu mirrors j313_select_cpu's cluster scan and direct dispatch.
// DSQs are FIFO. That deliberately leaves out the bounded reordering inside a DSQ
// that vtime allows (a waiter charged above vtime_now can be overtaken by
// newcomers clamped to base - slice). The stalls this sim checks are cross-DSQ
// and affinity waits, which do not depend on the order inside a DSQ.
//
// Swarm generation: each seed draws its own task count, class and affinity
// mix, hog ratio, burst/nap scales and regime churn.  Failures print the seed;
// the seed range is fixed, so a failure replays by rerunning the test.
const std = @import("std");

extern fn j313x_enqueue_dsq(cls: u32) u32;
extern fn j313x_dispatch_order(is_p: u32, reg: u32, spill: u32, starved: u32, out: *[nr_order]u32) u32;

const nr_cpus = 8;
const e_mask: u8 = 0x0F;
const p_mask: u8 = 0xF0;
const nr_order = 8; // J313_NR_ORDER
const dsq_mask: u32 = 0xFF; // J313_DSQ_MASK
const pinned_only: u32 = 0x100; // J313_PINNED_ONLY
const dsq_rt: u32 = 1;
const dsq_batch: u32 = 5;
const dsq_normal: u32 = 4;
const cls_rt: u32 = 0;
const cls_comp: u32 = 1;
const cls_focused: u32 = 2;
const cls_normal: u32 = 3;
const cls_batch: u32 = 4;
const reg_cool_ac: u32 = 0;
const reg_warm: u32 = 2;
const reg_hot_stress: u32 = 3;
const starve_ms: u64 = 250; // J313_STARVE_NS
const watchdog_ms: u64 = 5000; // J313_WATCHDOG_MS
const slice_dfl_ms: u32 = 20; // SCX_SLICE_DFL
const max_tasks = 24;

const State = enum { sleeping, queued, running };

const Task = struct {
    cls: u32,
    mask: u8,
    hog: bool,
    burst: u32,
    nap: u32,
    state: State = .sleeping,
    left: u32 = 1,
    since: u64 = 0,
    prev: u3 = 0,
    dsq: u32 = 0,
};

const Queue = struct {
    ids: [max_tasks]u8 = undefined,
    len: usize = 0,

    fn push(q: *Queue, id: u8) void {
        q.ids[q.len] = id;
        q.len += 1;
    }

    /// First queued task allowed on cpu; with pinned, also barred from the
    /// other cluster (move_pinned_to_local).
    fn takeFor(q: *Queue, tasks: []const Task, cpu: u3, pinned: bool) ?u8 {
        const other: u8 = if (isP(cpu)) e_mask else p_mask;
        for (q.ids[0..q.len], 0..) |id, i| {
            if (tasks[id].mask & bit(cpu) == 0) continue;
            if (pinned and tasks[id].mask & other != 0) continue;
            std.mem.copyForwards(u8, q.ids[i .. q.len - 1], q.ids[i + 1 .. q.len]);
            q.len -= 1;
            return id;
        }
        return null;
    }
};

const Cpu = struct {
    curr: ?u8 = null,
    slice: u32 = 0,
    idle: bool = true,
    resched: bool = false,
    expired: bool = false,
};

const Reach = struct {
    seeds: u64 = 0,
    hot_ticks: u64 = 0,
    spill_ticks: u64 = 0,
    pinned_dispatches: u64 = 0,
    pinned_tasks: u64 = 0,
    starved_dispatches: u64 = 0,
    kicks: u64 = 0,
    from_dsq: [6]u64 = @splat(0),
    max_wait_ms: u64 = 0,
    // Failing seeds by stuck task: [class][affinity: 0 both clusters, 1 E-only, 2 P-only].
    fail_by: [5][3]u64 = @splat(@splat(0)),
};

const Failure = struct {
    what: []const u8,
    task: u8,
    wait_ms: u64,
};

fn bit(cpu: u3) u8 {
    return @as(u8, 1) << cpu;
}

fn isP(cpu: u3) bool {
    return cpu >= 4;
}

fn sliceMs(cls: u32) u32 {
    return switch (cls) {
        cls_rt => 2,
        cls_comp => 3,
        else => 4,
    };
}

const Sim = struct {
    r: std.Random,
    now: u64 = 0,
    tasks: [max_tasks]Task = undefined,
    n: usize = 0,
    cpus: [nr_cpus]Cpu = @splat(.{}),
    q: [6]Queue = @splat(.{}),
    reg: u32 = 1,
    spill: bool = false,
    regime_period: u32 = 0,
    reach: *Reach,
    fail: ?Failure = null,

    fn setRegime(s: *Sim) void {
        s.reg = s.r.uintLessThan(u32, 4);
        s.spill = (s.reg == reg_cool_ac or s.reg == reg_warm) and s.r.uintLessThan(u32, 5) != 0;
    }

    fn idleIn(s: *Sim, allowed: u8) ?u3 {
        var cpu: u4 = 0;
        while (cpu < nr_cpus) : (cpu += 1) {
            const c: u3 = @intCast(cpu);
            if (allowed & bit(c) != 0 and s.cpus[c].idle) return c;
        }
        return null;
    }

    fn wakeCpu(s: *Sim, cpu: u3) void {
        if (!s.cpus[cpu].idle) return;
        s.cpus[cpu].idle = false;
        s.cpus[cpu].resched = true;
    }

    fn run(s: *Sim, cpu: u3, id: u8) void {
        const t = &s.tasks[id];
        if (t.state == .queued) {
            const w = s.now - t.since;
            if (w > s.reach.max_wait_ms) s.reach.max_wait_ms = w;
        }
        t.state = .running;
        t.prev = cpu;
        s.cpus[cpu].curr = id;
        s.cpus[cpu].slice = sliceMs(t.cls);
        s.cpus[cpu].idle = false;
    }

    fn enqueue(s: *Sim, id: u8) void {
        const t = &s.tasks[id];
        t.state = .queued;
        t.since = s.now;
        const dsq = j313x_enqueue_dsq(t.cls);
        t.dsq = dsq;
        s.q[dsq].push(id);
        if (dsq == dsq_rt) {
            // j313_enqueue's RT path: scx_bpf_pick_idle_cpu(p->cpus_ptr).
            if (s.idleIn(t.mask)) |c| {
                s.reach.kicks += 1;
                s.wakeCpu(c);
            }
        }
    }

    /// j313_select_cpu, then the wakeup path into ops.enqueue.
    fn wake(s: *Sim, id: u8) void {
        const t = &s.tasks[id];
        t.left = if (t.hog) 1 else 1 + s.r.uintLessThan(u32, t.burst);
        var prev = t.prev;
        if (t.mask & bit(prev) == 0) prev = @intCast(@ctz(t.mask));
        if (@popCount(t.mask) == 1) {
            if (s.cpus[prev].idle) return s.run(prev, id);
            return s.enqueueOn(id, prev);
        }
        const can_e = t.mask & e_mask != 0;
        const e_only = t.cls == cls_batch and !s.spill and can_e;
        const prefer_p = t.cls <= cls_focused or
            (t.cls == cls_normal and (s.reg == reg_cool_ac or s.reg == reg_warm));
        const prev_ok = if (e_only) !isP(prev) else if (prefer_p) isP(prev) else !isP(prev);
        if (prev_ok and s.cpus[prev].idle) return s.run(prev, id);
        if (e_only) {
            if (s.idleIn(t.mask & e_mask)) |c| return s.run(c, id);
            const target: u3 = if (!isP(prev)) prev else 0;
            return s.enqueueOn(id, target);
        }
        const found = if (prefer_p)
            s.idleIn(t.mask & p_mask) orelse s.idleIn(t.mask & e_mask)
        else
            s.idleIn(t.mask & e_mask) orelse
                (if (t.cls != cls_batch or s.spill) s.idleIn(t.mask & p_mask) else null);
        if (found) |c| return s.run(c, id);
        s.enqueueOn(id, prev);
    }

    fn enqueueOn(s: *Sim, id: u8, target: u3) void {
        const t = &s.tasks[id];
        // select_task_rq falls back to an allowed CPU when ops.select_cpu
        // returns one outside the mask.
        const cpu: u3 = if (t.mask & bit(target) != 0) target else @intCast(@ctz(t.mask));
        s.enqueue(id);
        s.wakeCpu(cpu); // wakeup_preempt: an ext task always preempts idle
    }

    fn starvedMask(s: *Sim) u32 {
        var m: u32 = 0;
        var d: u32 = 1;
        while (d <= 5) : (d += 1) {
            const q = &s.q[d];
            if (q.len > 0 and s.now - s.tasks[q.ids[0]].since > starve_ms) m |= @as(u32, 1) << @intCast(d);
        }
        return m;
    }

    fn dispatch(s: *Sim, cpu: u3) void {
        const c = &s.cpus[cpu];
        c.resched = false;
        var order: [nr_order]u32 = undefined;
        const starved = s.starvedMask();
        const n = j313x_dispatch_order(@intFromBool(isP(cpu)), s.reg, @intFromBool(s.spill), starved, &order);
        var pick: ?u8 = null;
        var from: u32 = 0;
        for (order[0..n]) |e| {
            const d = e & dsq_mask;
            if (s.q[d].takeFor(&s.tasks, cpu, e & pinned_only != 0)) |id| {
                pick = id;
                from = d;
                if (e & pinned_only != 0) s.reach.pinned_dispatches += 1;
                break;
            }
        }
        const expired = c.expired;
        c.expired = false;
        if (pick) |id| {
            s.reach.from_dsq[from] += 1;
            if (starved & (@as(u32, 1) << @intCast(from)) != 0) s.reach.starved_dispatches += 1;
            const t = &s.tasks[id];
            if (isP(cpu) and t.mask & e_mask != 0) {
                if (from == dsq_batch and !s.spill)
                    s.failWith("E-capable BATCH_BG ran on a P-core without P-spill", id);
                if (from == dsq_normal and s.reg >= reg_hot_stress)
                    s.failWith("E-capable NORMAL ran on a P-core in HOT", id);
            }
            if (expired) if (c.curr) |prev| s.enqueue(prev);
            s.run(cpu, id);
        } else if (expired and c.curr != null) {
            c.slice = slice_dfl_ms; // SCX_RQ_BAL_KEEP: prev keeps the CPU
        } else {
            c.curr = null;
            c.idle = true;
        }
    }

    fn failWith(s: *Sim, what: []const u8, id: u8) void {
        if (s.fail == null) s.fail = .{ .what = what, .task = id, .wait_ms = s.now - s.tasks[id].since };
    }

    fn tick(s: *Sim) void {
        if (s.regime_period != 0 and s.r.uintLessThan(u32, s.regime_period) == 0) s.setRegime();
        if (s.reg >= reg_hot_stress) s.reach.hot_ticks += 1;
        if (s.spill) s.reach.spill_ticks += 1;
        for (&s.cpus) |*c| {
            const id = c.curr orelse continue;
            const t = &s.tasks[id];
            c.slice -|= 1;
            if (!t.hog) t.left -|= 1;
            if (!t.hog and t.left == 0) {
                t.state = .sleeping;
                t.left = 1 + s.r.uintLessThan(u32, t.nap);
                c.curr = null;
                c.resched = true;
            } else if (c.slice == 0) {
                c.expired = true;
            }
        }
        for (s.tasks[0..s.n], 0..) |*t, i| {
            if (t.state != .sleeping) continue;
            t.left -|= 1;
            if (t.left == 0) s.wake(@intCast(i));
        }
        // Dispatch in a per-tick random CPU order (no CPU is always first).
        var cpus: [nr_cpus]u3 = .{ 0, 1, 2, 3, 4, 5, 6, 7 };
        s.r.shuffle(u3, &cpus);
        for (cpus) |cpu| {
            const c = &s.cpus[cpu];
            if (c.resched or c.expired or (c.curr == null and !c.idle)) s.dispatch(cpu);
        }
        for (s.tasks[0..s.n], 0..) |t, i| {
            if (t.state == .queued and s.now - t.since > watchdog_ms) {
                s.failWith("runnable task stall (> 5 s watchdog)", @intCast(i));
                break;
            }
        }
        s.now += 1;
    }
};

const Scenario = struct {
    n: usize,
    ms: u64,
};

fn pickMenu(r: std.Random, menu: []const u32) u32 {
    return menu[r.uintLessThan(usize, menu.len)];
}

fn genMask(r: std.Random, kinds: u8) u8 {
    while (true) {
        const k = r.uintLessThan(u3, 5);
        if (kinds & (@as(u8, 1) << k) == 0) continue;
        return switch (k) {
            0 => 0xFF,
            1 => e_mask,
            2 => p_mask,
            3 => bit(r.int(u3)),
            else => r.intRangeAtMost(u8, 1, 0xFF),
        };
    }
}

fn runSeed(seed: u64, reach: *Reach, verbose: bool) !void {
    var prng = std.Random.DefaultPrng.init(seed);
    const r = prng.random();
    var s = Sim{ .r = r, .reach = reach };
    s.n = pickMenu(r, &.{ 1, 2, 4, 5, 8, 9, 12, 16, 24 });
    var cls_on: u8 = 0;
    while (cls_on == 0) cls_on = r.int(u5);
    var kinds: u8 = 0;
    while (kinds == 0) kinds = r.int(u5);
    const hog_pct = pickMenu(r, &.{ 0, 25, 50, 90, 100 });
    const burst = pickMenu(r, &.{ 1, 3, 10, 50, 400 });
    const nap = pickMenu(r, &.{ 1, 10, 100, 1000 });
    s.regime_period = pickMenu(r, &.{ 0, 50, 500, 3000 });
    s.setRegime();
    for (s.tasks[0..s.n]) |*t| {
        var cls: u32 = r.uintLessThan(u32, 5);
        while (cls_on & (@as(u8, 1) << @intCast(cls)) == 0) cls = r.uintLessThan(u32, 5);
        t.* = .{
            .cls = cls,
            .mask = genMask(r, kinds),
            .hog = r.uintLessThan(u32, 100) < hog_pct,
            .burst = burst,
            .nap = nap,
            .left = 1 + r.uintLessThan(u32, 50),
            .prev = r.int(u3),
        };
        if (t.mask & e_mask == 0 or t.mask & p_mask == 0) reach.pinned_tasks += 1;
    }
    const ms: u64 = pickMenu(r, &.{ 12_000, 20_000 });
    reach.seeds += 1;
    while (s.now < ms and s.fail == null) s.tick();
    if (s.fail) |f| {
        const ft = s.tasks[f.task];
        const aff: usize = if (ft.mask & p_mask == 0) 1 else if (ft.mask & e_mask == 0) 2 else 0;
        reach.fail_by[ft.cls][aff] += 1;
        if (!verbose) return error.StarvationOrPolicyBreach;
        const t = s.tasks[f.task];
        std.debug.print(
            "\nj313 sim seed {d}: {s}\n  task {d}: cls={d} mask=0x{x:0>2} hog={} dsq={d} waited {d} ms at t={d} ms\n  regime={d} spill={} tasks={d}\n",
            .{ seed, f.what, f.task, t.cls, t.mask, t.hog, t.dsq, f.wait_ms, s.now, s.reg, s.spill, s.n },
        );
        for (s.cpus, 0..) |c, i| {
            if (c.curr) |id| {
                std.debug.print("  cpu{d}: runs task {d} (cls={d})\n", .{ i, id, s.tasks[id].cls });
            } else std.debug.print("  cpu{d}: idle\n", .{i});
        }
        return error.StarvationOrPolicyBreach;
    }
}

const seeds: u64 = 400;

test "j313 route DST: no runnable task outwaits the 5 s watchdog; thermal policy holds" {
    var reach = Reach{};
    var failures: u32 = 0;
    var seed: u64 = 0;
    while (seed < seeds) : (seed += 1) {
        runSeed(seed, &reach, failures < 3) catch {
            failures += 1;
        };
    }
    std.debug.print(
        "j313 sim reach: seeds={d} failing={d} hot_ticks={d} spill_ticks={d} pinned_dispatches={d} pinned_tasks={d} starved_dispatches={d} kicks={d} from_dsq={any} max_wait_ms={d}\n  failing by [class][both,E-only,P-only]={any}\n",
        .{ reach.seeds, failures, reach.hot_ticks, reach.spill_ticks, reach.pinned_dispatches, reach.pinned_tasks, reach.starved_dispatches, reach.kicks, reach.from_dsq, reach.max_wait_ms, reach.fail_by },
    );
    try std.testing.expectEqual(@as(u32, 0), failures);
    // Reach: the swarm must exercise every regime family, pinned affinity and every DSQ.
    try std.testing.expect(reach.hot_ticks > 0 and reach.spill_ticks > 0);
    try std.testing.expect(reach.pinned_tasks > 0 and reach.pinned_dispatches > 0);
    try std.testing.expect(reach.starved_dispatches > 0);
    for (reach.from_dsq[1..]) |d| try std.testing.expect(d > 0);
}
