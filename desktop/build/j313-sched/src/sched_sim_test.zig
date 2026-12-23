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
// (route_export.c) exactly as j313_sched.bpf.c includes it: DSQ choice, drain
// order, slices, vtime placement and charging, rescue and cpuperf targets.  The
// model keeps only the sched_ext semantics the promise depends on:
//   - scx_bpf_dsq_move_to_local takes the first queued task allowed on the CPU,
//     and a pinned-only entry the first one also barred from the other cluster;
//   - a DSQ is starved when its head (scx_bpf_dsq_peek) waited > 250 ms;
//   - an expiring task keeps its CPU when ops.dispatch finds nothing
//     (no SCX_OPS_ENQ_LAST), otherwise it is put back through ops.enqueue;
//   - an idle CPU dispatches only when a wakeup targets it or it is kicked.
// select_cpu mirrors j313_select_cpu's cluster scan and direct dispatch.
//   - a vtime DSQ is ordered by dsq_vtime with ties in arrival order, so a
//     newcomer overtakes every waiter with a later vtime; DSQ 1 is FIFO;
//   - class clocks advance only when a task with a later vtime starts running;
//   - a CPU keeps its last cpuperf target until it is set again.
// Not modelled: RT preempt kicks of a busy P-core.
//
// Three more promises follow from the vtime model: a stint is charged for exactly
// the time it ran (scaled by weight), a waiter trails its class clock by at most
// one stint's charge whatever class it came from, and a frequency cap never
// reaches a latency-critical class or outlives its regime.
//
// Swarm generation: each seed draws its own task count, class, weight and
// affinity mix, hog ratio, burst/nap scales, class clocks, focus churn and
// regime churn.  Failures print the seed; the seed range is fixed, so a failure
// replays by rerunning the test.  J313_SIM_SEEDS=N runs seeds 0..N as a soak.
const std = @import("std");

extern fn j313x_enqueue_dsq(cls: u32) u32;
extern fn j313x_dispatch_order(is_p: u32, reg: u32, spill: u32, starved: u32, out: *[nr_order]u32) u32;
extern fn j313x_slice_ns(cls: u32, batch_slice: u64) u64;
extern fn j313x_class_vtime(vtime: u64, old_cls: u32, cls: u32, base: u64) u64;
extern fn j313x_enqueue_vtime(vtime: u64, base: u64, slice: u64) u64;
extern fn j313x_charge(granted: u64, left: u64, weight: u32) u64;
extern fn j313x_waited(now: u64, since: u64, ns: u64) u32;
extern fn j313x_rescue_due(now: u64, last_scan: u64) u32;
extern fn j313x_cpuperf(is_p: u32, cls: u32, e_cap: u32, p_cap: u32) u32;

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
const ns_per_ms: u64 = 1_000_000;
const starve_ns: u64 = 250 * ns_per_ms; // J313_STARVE_NS
const overdue_ns: u64 = 1000 * ns_per_ms; // J313_OVERDUE_NS
const vblank_ms: u64 = 16;
const perf_one: u32 = 1024; // SCX_CPUPERF_ONE
const watchdog_ms: u64 = 5000; // J313_WATCHDOG_MS
const slice_dfl_ms: u32 = 20; // SCX_SLICE_DFL
const max_tasks = 48;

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
    weight: u32 = 100,
    vtime: u64 = 0, // p->scx.dsq_vtime
    slice_ns: u64 = 0, // p->scx.slice as inserted
    ctx_cls: u32 = 0, // j313_task_ctx.cls, zeroed like new task storage
};

const Queue = struct {
    ids: [max_tasks]u8 = undefined,
    len: usize = 0,

    /// Returns how many older waiters the task overtook.
    fn insertVtime(q: *Queue, tasks: []const Task, id: u8) usize {
        var at = q.len;
        while (at > 0 and before(tasks[id].vtime, tasks[q.ids[at - 1]].vtime)) at -= 1;
        return q.insertAt(at, id);
    }

    fn insertAt(q: *Queue, at: usize, id: u8) usize {
        std.mem.copyBackwards(u8, q.ids[at + 1 .. q.len + 1], q.ids[at..q.len]);
        q.ids[at] = id;
        q.len += 1;
        return q.len - 1 - at;
    }

    /// First queued task allowed on cpu; with pinned, also barred from the
    /// other cluster, and with overdue_at, also waiting past J313_OVERDUE_NS
    /// at that time (move_matching_to_local).
    fn takeFor(q: *Queue, tasks: []const Task, cpu: u3, pinned: bool, overdue_at: ?u64) ?u8 {
        const other: u8 = if (isP(cpu)) e_mask else p_mask;
        for (q.ids[0..q.len], 0..) |id, i| {
            if (tasks[id].mask & bit(cpu) == 0) continue;
            if (pinned and tasks[id].mask & other != 0) continue;
            if (overdue_at) |now| if (j313x_waited(now, tasks[id].since * ns_per_ms, overdue_ns) == 0) continue;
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
    granted_ns: u64 = 0, // j313_task_ctx.slice_ns of curr
    ran: u32 = 0,
    kept: bool = false,
    last_scan: u64 = 0,
    perf: u32 = perf_one,
};

const Reach = struct {
    seeds: u64 = 0,
    hot_ticks: u64 = 0,
    spill_ticks: u64 = 0,
    pinned_dispatches: u64 = 0,
    pinned_tasks: u64 = 0,
    starved_dispatches: u64 = 0,
    kicks: u64 = 0,
    requeue_kicks: u64 = 0,
    overtakes: u64 = 0,
    rescues: u64 = 0,
    // Rescued although the DSQ's head was fresh: head-only checks see nothing.
    hidden_rescues: u64 = 0,
    class_changes: u64 = 0,
    long_batch_stints: u64 = 0,
    capped_stints: u64 = 0,
    uncapped_after_cap: u64 = 0,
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

fn before(a: u64, b: u64) bool {
    return @as(i64, @bitCast(a -% b)) < 0;
}

/// obs-sampler's batch slice per regime.
fn batchSliceNs(reg: u32) u64 {
    return ([_]u64{ 6, 4, 3, 2 })[reg] * ns_per_ms;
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
    focus_period: u32 = 0,
    cls_on: u8 = 0,
    e_cap: u32 = 0,
    p_cap: u32 = 0,
    vtime_now: [5]u64 = @splat(0),
    reach: *Reach,
    fail: ?Failure = null,

    fn setRegime(s: *Sim) void {
        s.reg = s.r.uintLessThan(u32, 4);
        s.spill = (s.reg == reg_cool_ac or s.reg == reg_warm) and s.r.uintLessThan(u32, 5) != 0;
        s.e_cap = if (s.reg == reg_cool_ac) 0 else pickMenu(s.r, &.{ 0, 1, 640, 1023, 1024 });
        s.p_cap = if (s.reg == reg_cool_ac) 0 else pickMenu(s.r, &.{ 0, 0, 512 });
    }

    fn nowNs(s: *const Sim) u64 {
        return s.now * ns_per_ms;
    }

    /// Focus moves, or segel's heartbeat goes stale: the task's next
    /// select_cpu or enqueue classifies it differently.
    fn changeClass(s: *Sim) void {
        s.tasks[s.r.uintLessThan(usize, s.n)].cls = pickClass(s.r, s.cls_on);
    }

    fn setClass(s: *Sim, t: *Task) void {
        if (t.ctx_cls == t.cls) return;
        t.vtime = j313x_class_vtime(t.vtime, t.ctx_cls, t.cls, s.vtime_now[t.cls]);
        t.ctx_cls = t.cls;
        s.reach.class_changes += 1;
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
        const c = &s.cpus[cpu];
        c.curr = id;
        c.slice = @intCast(t.slice_ns / ns_per_ms);
        c.idle = false;
        // j313_running
        c.granted_ns = t.slice_ns;
        c.ran = 0;
        c.kept = false;
        if (before(s.vtime_now[t.ctx_cls], t.vtime)) s.vtime_now[t.ctx_cls] = t.vtime;
        const was = c.perf;
        c.perf = j313x_cpuperf(@intFromBool(isP(cpu)), t.ctx_cls, s.e_cap, s.p_cap);
        if (c.perf < perf_one) s.reach.capped_stints += 1;
        if (was < perf_one and c.perf == perf_one) s.reach.uncapped_after_cap += 1;
        if (t.ctx_cls <= cls_focused and c.perf != perf_one)
            s.failWith("latency-critical class ran frequency-capped", id);
        if (s.reg == reg_cool_ac and c.perf != perf_one)
            s.failWith("frequency cap outlived its regime", id);
        if (!isP(cpu) and t.ctx_cls == cls_batch and s.e_cap != 0 and c.perf != s.e_cap)
            s.failWith("BATCH_BG on an E-core ignored e_cap_hint", id);
    }

    /// j313_stopping.
    fn stop(s: *Sim, cpu: u3, id: u8) void {
        const c = &s.cpus[cpu];
        const t = &s.tasks[id];
        const charge = j313x_charge(c.granted_ns, c.slice * ns_per_ms, t.weight);
        t.vtime +%= charge;
        const ran = @as(u64, c.ran) * ns_per_ms * 100 / t.weight;
        if (t.ctx_cls == cls_batch and c.ran > 4 and !c.kept) s.reach.long_batch_stints += 1;
        // A kept task had the CPU to itself, so its extra time is free.
        if (if (c.kept) charge > ran else charge != ran)
            s.failWith("stint charged for time it did not run, or not charged for time it did", id);
    }

    fn enqueue(s: *Sim, id: u8) void {
        const t = &s.tasks[id];
        t.state = .queued;
        t.since = s.now;
        const dsq = j313x_enqueue_dsq(t.cls);
        t.dsq = dsq;
        s.setClass(t);
        t.slice_ns = j313x_slice_ns(t.cls, batchSliceNs(s.reg));
        s.reach.overtakes += if (dsq == dsq_rt)
            s.q[dsq].insertAt(s.q[dsq].len, id)
        else blk: {
            t.vtime = if (t.cls == cls_comp)
                (s.now + vblank_ms - s.now % vblank_ms - 2) * ns_per_ms
            else
                j313x_enqueue_vtime(t.vtime, s.vtime_now[t.cls], t.slice_ns);
            // One stint's charge is the most a task can owe its class clock.
            const owed = batchSliceNs(reg_cool_ac) * 100 / t.weight;
            if (t.cls != cls_comp and before(s.vtime_now[t.cls] +% owed, t.vtime))
                s.failWith("queued farther behind its class than its own runtime", id);
            break :blk s.q[dsq].insertVtime(&s.tasks, id);
        };
        if (dsq == dsq_rt) {
            // j313_enqueue's RT path: scx_bpf_pick_idle_cpu(p->cpus_ptr).
            if (s.idleIn(t.mask)) |c| {
                s.reach.kicks += 1;
                s.wakeCpu(c);
            }
        } else if (t.cls >= cls_normal) {
            if (s.idleIn(t.mask & e_mask)) |c| {
                s.reach.requeue_kicks += 1;
                s.wakeCpu(c);
            }
        }
    }

    /// j313_select_cpu, then the wakeup path into ops.enqueue.
    fn wake(s: *Sim, id: u8) void {
        const t = &s.tasks[id];
        s.setClass(t);
        t.slice_ns = if (@popCount(t.mask) == 1) 3 * ns_per_ms else j313x_slice_ns(t.cls, batchSliceNs(s.reg));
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
            if (q.len > 0 and j313x_waited(s.nowNs(), s.tasks[q.ids[0]].since * ns_per_ms, starve_ns) != 0) m |= @as(u32, 1) << @intCast(d);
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
        if (j313x_rescue_due(s.nowNs(), c.last_scan) != 0) {
            c.last_scan = s.nowNs();
            for (order[0..n]) |e| {
                const d = e & dsq_mask;
                if (s.q[d].takeFor(&s.tasks, cpu, e & pinned_only != 0, s.nowNs())) |id| {
                    pick = id;
                    from = d;
                    s.reach.rescues += 1;
                    if (starved & (@as(u32, 1) << @intCast(d)) == 0) s.reach.hidden_rescues += 1;
                    break;
                }
            }
        }
        if (pick == null) for (order[0..n]) |e| {
            const d = e & dsq_mask;
            if (s.q[d].takeFor(&s.tasks, cpu, e & pinned_only != 0, null)) |id| {
                pick = id;
                from = d;
                if (e & pinned_only != 0) s.reach.pinned_dispatches += 1;
                break;
            }
        };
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
            if (expired) if (c.curr) |prev| {
                s.stop(cpu, prev);
                s.enqueue(prev);
            };
            s.run(cpu, id);
        } else if (expired and c.curr != null) {
            c.kept = true;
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
        if (s.focus_period != 0 and s.r.uintLessThan(u32, s.focus_period) == 0) s.changeClass();
        if (s.reg >= reg_hot_stress) s.reach.hot_ticks += 1;
        if (s.spill) s.reach.spill_ticks += 1;
        for (&s.cpus, 0..) |*c, cpu| {
            const id = c.curr orelse continue;
            c.ran += 1;
            const t = &s.tasks[id];
            c.slice -|= 1;
            if (!t.hog) t.left -|= 1;
            if (!t.hog and t.left == 0) {
                s.stop(@intCast(cpu), id);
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

fn pickMenu(r: std.Random, menu: []const u32) u32 {
    return menu[r.uintLessThan(usize, menu.len)];
}

fn pickClass(r: std.Random, on: u8) u32 {
    while (true) {
        const cls = r.uintLessThan(u32, 5);
        if (on & (@as(u8, 1) << @intCast(cls)) != 0) return cls;
    }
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
    s.n = pickMenu(r, &.{ 1, 2, 4, 5, 8, 9, 12, 16, 24, 48 });
    while (s.cls_on == 0) s.cls_on = r.int(u5);
    var kinds: u8 = 0;
    while (kinds == 0) kinds = r.int(u5);
    const hog_pct = pickMenu(r, &.{ 0, 25, 50, 90, 100 });
    const burst = pickMenu(r, &.{ 1, 3, 10, 50, 400 });
    const nap = pickMenu(r, &.{ 1, 10, 100, 1000 });
    s.regime_period = pickMenu(r, &.{ 0, 50, 500, 3000 });
    s.focus_period = pickMenu(r, &.{ 0, 0, 20, 500 });
    s.now = pickMenu(r, &.{ 1, 1000, 50_000_000 });
    for (&s.vtime_now) |*v| v.* = @as(u64, pickMenu(r, &.{ 0, 1, 5000, 40_000_000 })) * ns_per_ms;
    const weights: []const u32 = switch (r.uintLessThan(u32, 3)) {
        0 => &.{100},
        1 => &.{ 10, 100, 300 },
        else => &.{ 1, 3, 33, 100, 1000, 10000 },
    };
    s.setRegime();
    for (s.tasks[0..s.n]) |*t| {
        t.* = .{
            .cls = pickClass(r, s.cls_on),
            .weight = pickMenu(r, weights),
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
    const end = s.now + ms;
    while (s.now < end and s.fail == null) s.tick();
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

fn seedCount() u64 {
    const n = std.c.getenv("J313_SIM_SEEDS") orelse return 400;
    return std.fmt.parseInt(u64, std.mem.span(n), 10) catch @panic("J313_SIM_SEEDS must be a number");
}

test "j313 route DST: no runnable task outwaits the 5 s watchdog; thermal policy holds" {
    var reach = Reach{};
    const seeds = seedCount();
    var failures: u32 = 0;
    var seed: u64 = 0;
    while (seed < seeds) : (seed += 1) {
        runSeed(seed, &reach, failures < 3) catch {
            failures += 1;
        };
    }
    std.debug.print(
        "j313 sim reach: seeds={d} failing={d} hot_ticks={d} spill_ticks={d} pinned_dispatches={d} pinned_tasks={d} starved_dispatches={d} kicks={d} requeue_kicks={d} overtakes={d} rescues={d} hidden_rescues={d} class_changes={d} long_batch_stints={d} capped_stints={d} uncapped_after_cap={d} from_dsq={any} max_wait_ms={d}\n  failing by [class][both,E-only,P-only]={any}\n",
        .{ reach.seeds, failures, reach.hot_ticks, reach.spill_ticks, reach.pinned_dispatches, reach.pinned_tasks, reach.starved_dispatches, reach.kicks, reach.requeue_kicks, reach.overtakes, reach.rescues, reach.hidden_rescues, reach.class_changes, reach.long_batch_stints, reach.capped_stints, reach.uncapped_after_cap, reach.from_dsq, reach.max_wait_ms, reach.fail_by },
    );
    try std.testing.expectEqual(@as(u32, 0), failures);
    // Reach: the swarm must exercise every regime family, pinned affinity and every DSQ.
    try std.testing.expect(reach.hot_ticks > 0 and reach.spill_ticks > 0);
    try std.testing.expect(reach.pinned_tasks > 0 and reach.pinned_dispatches > 0);
    try std.testing.expect(reach.starved_dispatches > 0);
    // Reach: a P-core put back a task while an E-core that could take it idled.
    try std.testing.expect(reach.requeue_kicks > 0);
    // Reach: the vtime order hid a waiter past the watchdog's reach, stints
    // outran the default slice, and capped CPUs went back to full speed.
    try std.testing.expect(reach.overtakes > 0 and reach.hidden_rescues > 0 and reach.class_changes > 0);
    try std.testing.expect(reach.long_batch_stints > 0);
    try std.testing.expect(reach.capped_stints > 0 and reach.uncapped_after_cap > 0);
    for (reach.from_dsq[1..]) |d| try std.testing.expect(d > 0);
}
