/* J313 M1 sched_ext BPF scheduler (4E Icestorm + 4P Firestorm, linux-asahi 7.3.7).
 *
 * Five semantic Dispatch Queues (DSQs) with asymmetric cluster drain orders:
 *   Firestorm P-cores (4..7): RT_INTERACTIVE -> COMPOSITOR -> FOCUSED
 *                             -> NORMAL (when cool) -> BATCH_BG (COOL_AC only)
 *   Icestorm  E-cores (0..3): RT_INTERACTIVE -> NORMAL -> BATCH_BG
 *                             -> FOCUSED -> COMPOSITOR
 * A cluster still drains its own pinned tasks from DSQs it skips, and a DSQ
 * whose head waited > 250 ms goes first (j313_route.h).
 *
 * Fail-open safety:
 *   - 5 s strict watchdog (.timeout_ms = 5000) auto-ejects to EEVDF on stall
 *   - 250 ms anti-starvation floor across DSQs, plus a 1 s rescue of waiters
 *     that vtime order keeps behind the head
 *   - Stale focus_map (>500 ms) disables focus/vblank boost cleanly
 *   - Stale policy_map (>15 s) degrades to safe E-only COOL_BAT policy
 *   - Explicit CPU affinity (e.g. virke pinFast on CPU 7) always respected
 *   - Per-CPU kthreads stay on SCX_DSQ_LOCAL
 *   - beatdropd SCHED_FIFO 70 runs in Linux RT class strictly above sched_ext
 */

#include "vmlinux.h"
#include <bpf/bpf_helpers.h>
#include <bpf/bpf_tracing.h>
#include <bpf/bpf_core_read.h>

#define BPF_STRUCT_OPS(name, args...) \
    SEC("struct_ops/" #name) BPF_PROG(name, ##args)

#define BPF_STRUCT_OPS_SLEEPABLE(name, args...) \
    SEC("struct_ops.s/" #name) BPF_PROG(name, ##args)

#define __BPF__ 1
#include "j313_abi.h"
#include "j313_route.h"

/* The iterator bpf_for_each declares, as sched_ext's common.bpf.h names it. */
#ifndef BPF_FOR_EACH_ITER
#define BPF_FOR_EACH_ITER (&___it)
#endif

#ifndef PF_KTHREAD
#define PF_KTHREAD 0x00200000
#endif

struct j313_task_ctx {
    __u64 enqueued_ns;
    __u64 slice_ns; /* slice left when the current stint began */
    __u32 cls;
    __u32 pad;
};

/* Pinned maps under /sys/fs/bpf/j313_sched/ */
struct {
    __uint(type, BPF_MAP_TYPE_ARRAY);
    __uint(max_entries, 1);
    __uint(map_flags, BPF_F_MMAPABLE);
    __type(key, __u32);
    __type(value, struct j313_focus);
} focus_map SEC(".maps");

struct {
    __uint(type, BPF_MAP_TYPE_ARRAY);
    __uint(max_entries, 1);
    __uint(map_flags, BPF_F_MMAPABLE);
    __type(key, __u32);
    __type(value, struct j313_policy);
} policy_map SEC(".maps");

struct {
    __uint(type, BPF_MAP_TYPE_HASH);
    __uint(max_entries, 1024);
    __type(key, __u32);   /* tgid */
    __type(value, __u32); /* enum j313_class */
} class_map SEC(".maps");

struct {
    __uint(type, BPF_MAP_TYPE_HASH);
    __uint(max_entries, 256);
    __type(key, __u64);   /* cgroup v2 inode id (kernfs_node->id) */
    __type(value, __u32); /* enum j313_class */
} cgroup_map SEC(".maps");

struct {
    __uint(type, BPF_MAP_TYPE_PERCPU_ARRAY);
    __uint(max_entries, 1);
    __type(key, __u32);
    __type(value, struct j313_stats);
} stats_map SEC(".maps");

/* Internal maps (not pinned) */
struct {
    __uint(type, BPF_MAP_TYPE_TASK_STORAGE);
    __uint(map_flags, BPF_F_NO_PREALLOC);
    __type(key, int);
    __type(value, struct j313_task_ctx);
} task_ctx_map SEC(".maps");

struct {
    __uint(type, BPF_MAP_TYPE_ARRAY);
    __uint(max_entries, 1);
    __type(key, __u32);
    __type(value, struct j313_exit_state);
} exit_map SEC(".maps");

/* Monotonic vtime watermarks per class (bounded lag credit). */
static __u64 vtime_now[CLS_COUNT];

static __u64 rescue_scan_ns[J313_NR_CPUS];

/* Last target per CPU: each scx_bpf_cpuperf_set re-evaluates schedutil. */
static __u32 cpuperf_now[J313_NR_CPUS];

static __always_inline bool is_p_core(s32 cpu)
{
    return cpu >= J313_P_START && cpu < J313_P_END;
}

static __always_inline bool vtime_before(__u64 a, __u64 b)
{
    return (__s64)(a - b) < 0;
}

static __always_inline struct j313_stats *get_stats(void)
{
    __u32 zero = 0;
    return bpf_map_lookup_elem(&stats_map, &zero);
}

static __always_inline void record_wake_lat(struct j313_stats *st, __u64 lat_ns)
{
    if (!st)
        return;
    __u64 us = lat_ns / 1000ULL;
    if (us < 50)
        st->wake_lat_buckets[0]++;
    else if (us < 200)
        st->wake_lat_buckets[1]++;
    else if (us < 500)
        st->wake_lat_buckets[2]++;
    else if (us < 1000)
        st->wake_lat_buckets[3]++;
    else if (us < 2000)
        st->wake_lat_buckets[4]++;
    else if (us < 5000)
        st->wake_lat_buckets[5]++;
    else if (us < 15000)
        st->wake_lat_buckets[6]++;
    else
        st->wake_lat_buckets[7]++;
}

static __always_inline bool policy_is_fresh(const struct j313_policy *pol, __u64 now)
{
    if (!pol || !pol->updated_ns)
        return false;
    if (pol->flags & J313_POLICY_FLAG_PINNED)
        return true;
    return now >= pol->updated_ns && (now - pol->updated_ns) < J313_POLICY_STALE_NS;
}

static __always_inline __u32 effective_regime(const struct j313_policy *pol, __u64 now)
{
    if (!policy_is_fresh(pol, now))
        return REGIME_COOL_BAT; /* safe default: E-only batch */
    return pol->regime <= REGIME_HOT_STRESS ? pol->regime : REGIME_COOL_BAT;
}

static __always_inline bool allow_p_spill(const struct j313_policy *pol, __u64 now)
{
    if (!policy_is_fresh(pol, now))
        return false;
    return (pol->regime == REGIME_COOL_AC || pol->regime == REGIME_WARM) &&
           pol->allow_p_spill != 0;
}

static __always_inline __u64 batch_slice_ns(const struct j313_policy *pol, __u64 now)
{
    if (policy_is_fresh(pol, now) &&
        pol->batch_slice_us >= 1000 && pol->batch_slice_us <= 10000)
        return (__u64)pol->batch_slice_us * 1000ULL;
    return J313_SLICE_DFL_NS;
}

static __always_inline __u32 classify_task(struct task_struct *p,
                                           const struct j313_focus *f,
                                           __u64 now)
{
    __u32 tgid = p->tgid;
    __u32 *explicit_cls = bpf_map_lookup_elem(&class_map, &tgid);
    if (explicit_cls && *explicit_cls < CLS_COUNT) {
        /* Allow focus_map to temporarily promote a focused Chrome renderer. */
        if (*explicit_cls == CLS_BATCH_BG && f && f->compositor_tgid &&
            now >= f->frame_start_ns && (now - f->frame_start_ns) < J313_FOCUS_STALE_NS) {
            if (f->focused_tgid &&
                (tgid == f->focused_tgid || tgid == f->focused_aux_tgid))
                return CLS_FOCUSED;
        }
        return *explicit_cls;
    }

    /* Compositor & focused Wayland client boost while segel heartbeat is fresh. */
    if (f && f->compositor_tgid &&
        now >= f->frame_start_ns && (now - f->frame_start_ns) < J313_FOCUS_STALE_NS) {
        if (tgid == f->compositor_tgid)
            return CLS_COMPOSITOR;
        if (f->focused_tgid &&
            (tgid == f->focused_tgid || tgid == f->focused_aux_tgid))
            return CLS_FOCUSED;
    }

    /* Check cgroup v2 inode id (catches every descendant of /heavy/job-*). */
    __u64 cg_id = BPF_CORE_READ(p, cgroups, dfl_cgrp, kn, id);
    if (cg_id) {
        __u32 *cg_cls = bpf_map_lookup_elem(&cgroup_map, &cg_id);
        if (cg_cls && *cg_cls < CLS_COUNT)
            return *cg_cls;
    }
    return CLS_NORMAL;
}

static __always_inline struct j313_task_ctx *set_class(struct task_struct *p, __u32 cls)
{
    struct j313_task_ctx *tctx = bpf_task_storage_get(&task_ctx_map, p, 0,
                                                      BPF_LOCAL_STORAGE_GET_F_CREATE);
    if (tctx && tctx->cls != cls && cls < CLS_COUNT) {
        scx_bpf_task_set_dsq_vtime(p, j313_class_vtime(p->scx.dsq_vtime, tctx->cls, cls,
                                                       vtime_now[cls]));
        tctx->cls = cls;
    }
    return tctx;
}

static __always_inline bool can_run_e(struct task_struct *p)
{
    return bpf_cpumask_test_cpu(0, p->cpus_ptr) ||
           bpf_cpumask_test_cpu(1, p->cpus_ptr) ||
           bpf_cpumask_test_cpu(2, p->cpus_ptr) ||
           bpf_cpumask_test_cpu(3, p->cpus_ptr);
}

static __always_inline bool can_run_p(struct task_struct *p)
{
    return bpf_cpumask_test_cpu(4, p->cpus_ptr) ||
           bpf_cpumask_test_cpu(5, p->cpus_ptr) ||
           bpf_cpumask_test_cpu(6, p->cpus_ptr) ||
           bpf_cpumask_test_cpu(7, p->cpus_ptr);
}

static __always_inline s32 find_idle_in_range(struct task_struct *p, s32 start, s32 end)
{
    s32 cpu;
    for (cpu = start; cpu < end; cpu++) {
        if (bpf_cpumask_test_cpu(cpu, p->cpus_ptr) &&
            scx_bpf_test_and_clear_cpu_idle(cpu))
            return cpu;
    }
    return -1;
}

static __always_inline void kick_p_for_preempt(void)
{
    struct j313_stats *st = get_stats();
    s32 cpu;
    /* Prefer kicking a P-core currently running NORMAL or BATCH_BG. */
    for (cpu = J313_P_START; cpu < J313_P_END; cpu++) {
        struct task_struct *curr = scx_bpf_cpu_curr(cpu);
        if (!curr) {
            scx_bpf_kick_cpu(cpu, SCX_KICK_IDLE);
            return;
        }
        struct j313_task_ctx *cctx = bpf_task_storage_get(&task_ctx_map, curr, 0, 0);
        if (!cctx || cctx->cls >= CLS_NORMAL) {
            scx_bpf_kick_cpu(cpu, SCX_KICK_PREEMPT);
            if (st)
                st->preempt_kicks++;
            return;
        }
    }
    /* Fallback: preempt P-core 4. */
    scx_bpf_kick_cpu(J313_P_START, SCX_KICK_PREEMPT);
    if (st)
        st->preempt_kicks++;
}

s32 BPF_STRUCT_OPS(j313_select_cpu, struct task_struct *p, s32 prev_cpu, u64 wake_flags)
{
    __u32 zero = 0;
    __u64 now = bpf_ktime_get_ns();
    struct j313_focus *f = bpf_map_lookup_elem(&focus_map, &zero);
    struct j313_policy *pol = bpf_map_lookup_elem(&policy_map, &zero);
    struct j313_stats *st = get_stats();
    __u32 cls = classify_task(p, f, now);
    set_class(p, cls);

    /* Per-CPU pinned tasks (kworkers, virke pinFast) stay on their allowed CPU. */
    if (p->nr_cpus_allowed == 1) {
        if (prev_cpu >= 0 && prev_cpu < J313_NR_CPUS &&
            bpf_cpumask_test_cpu(prev_cpu, p->cpus_ptr) &&
            scx_bpf_test_and_clear_cpu_idle(prev_cpu)) {
            scx_bpf_dsq_insert(p, SCX_DSQ_LOCAL, 3000000ULL, 0);
            if (st)
                st->direct_local++;
            return prev_cpu;
        }
        return prev_cpu;
    }

    bool can_e = can_run_e(p);
    bool spill = allow_p_spill(pol, now);
    __u32 reg = effective_regime(pol, now);
    bool e_only = (cls == CLS_BATCH_BG) && !spill && can_e;
    bool prefer_p = (cls <= CLS_FOCUSED) ||
                    (cls == CLS_NORMAL && (reg == REGIME_COOL_AC || reg == REGIME_WARM));

    __u64 slice = j313_slice_ns(cls, batch_slice_ns(pol, now));

    /* Fast path: reuse prev_cpu if it matches cluster policy and is idle. */
    if (prev_cpu >= 0 && prev_cpu < J313_NR_CPUS) {
        bool prev_ok = e_only ? !is_p_core(prev_cpu) :
                       (prefer_p ? is_p_core(prev_cpu) : !is_p_core(prev_cpu));
        if (prev_ok && bpf_cpumask_test_cpu(prev_cpu, p->cpus_ptr) &&
            scx_bpf_test_and_clear_cpu_idle(prev_cpu)) {
            scx_bpf_dsq_insert(p, SCX_DSQ_LOCAL, slice, 0);
            if (st)
                st->direct_local++;
            return prev_cpu;
        }
    }

    /* Cluster-scoped idle scan. */
    s32 idle_cpu;
    if (e_only) {
        idle_cpu = find_idle_in_range(p, J313_E_START, J313_E_END);
        if (idle_cpu >= 0) {
            scx_bpf_dsq_insert(p, SCX_DSQ_LOCAL, slice, 0);
            if (st)
                st->direct_local++;
            return idle_cpu;
        }
        /* Never wake a sleeping P-core for E-only batch. */
        return (prev_cpu >= 0 && prev_cpu < J313_E_END &&
                bpf_cpumask_test_cpu(prev_cpu, p->cpus_ptr)) ? prev_cpu : 0;
    }

    if (prefer_p) {
        idle_cpu = find_idle_in_range(p, J313_P_START, J313_P_END);
        if (idle_cpu < 0)
            idle_cpu = find_idle_in_range(p, J313_E_START, J313_E_END);
    } else {
        idle_cpu = find_idle_in_range(p, J313_E_START, J313_E_END);
        if (idle_cpu < 0 && (cls != CLS_BATCH_BG || spill))
            idle_cpu = find_idle_in_range(p, J313_P_START, J313_P_END);
    }

    if (idle_cpu >= 0) {
        scx_bpf_dsq_insert(p, SCX_DSQ_LOCAL, slice, 0);
        if (st) {
            st->direct_local++;
            if (cls == CLS_BATCH_BG && is_p_core(idle_cpu))
                st->p_spills++;
        }
        return idle_cpu;
    }

    return prev_cpu;
}

void BPF_STRUCT_OPS(j313_enqueue, struct task_struct *p, u64 enq_flags)
{
    __u32 zero = 0;
    __u64 now = bpf_ktime_get_ns();
    struct j313_focus *f = bpf_map_lookup_elem(&focus_map, &zero);
    struct j313_policy *pol = bpf_map_lookup_elem(&policy_map, &zero);
    __u32 cls = classify_task(p, f, now);

    struct j313_task_ctx *tctx = set_class(p, cls);
    if (tctx && !tctx->enqueued_ns)
        tctx->enqueued_ns = now;

    /* Per-CPU kernel threads go straight to SCX_DSQ_LOCAL on their CPU. */
    if ((p->flags & PF_KTHREAD) && p->nr_cpus_allowed == 1) {
        scx_bpf_dsq_insert(p, SCX_DSQ_LOCAL, 2000000ULL, enq_flags);
        return;
    }

    if (cls == CLS_RT_INTERACTIVE) {
        scx_bpf_dsq_insert(p, DSQ_RT_INTERACTIVE, 2000000ULL, enq_flags);
        s32 cpu = scx_bpf_pick_idle_cpu(p->cpus_ptr, 0);
        if (cpu >= 0)
            scx_bpf_kick_cpu(cpu, SCX_KICK_IDLE);
        else
            kick_p_for_preempt();
        return;
    }

    if (cls == CLS_COMPOSITOR) {
        __u64 vtime = now;
        if (f && f->next_vblank_ns > now) {
            __u64 lead = f->next_vblank_ns - now;
            vtime = (lead > J313_VBLANK_LEAD_NS) ? (f->next_vblank_ns - J313_VBLANK_LEAD_NS) : now;
            if (lead < J313_VBLANK_PREEMPT_NS)
                kick_p_for_preempt();
        }
        scx_bpf_dsq_insert_vtime(p, DSQ_COMPOSITOR, 3000000ULL, vtime, enq_flags);
        return;
    }

    /* CLS_FOCUSED, CLS_NORMAL or CLS_BATCH_BG */
    __u64 slice = j313_slice_ns(cls, batch_slice_ns(pol, now));
    __u32 idx = cls < CLS_COUNT ? cls : CLS_NORMAL;
    __u64 vtime = j313_enqueue_vtime(p->scx.dsq_vtime, vtime_now[idx], slice);
    scx_bpf_dsq_insert_vtime(p, j313_enqueue_dsq(cls), slice, vtime, enq_flags);

    /* P-cores close these DSQs to E-capable tasks when the regime says so, and
     * a task put back by a P-core has no wakeup of its own, so nothing else
     * would rouse an idle E-core for it. */
    if (cls >= CLS_NORMAL) {
        s32 idle = find_idle_in_range(p, J313_E_START, J313_E_END);
        if (idle >= 0)
            scx_bpf_kick_cpu(idle, SCX_KICK_IDLE);
    }
}

/* Bit (1 << dsq) for every DSQ whose head has waited past J313_STARVE_NS. */
static __always_inline __u32 starved_dsqs(__u64 now)
{
    __u32 mask = 0;
    __u64 dsq;
    for (dsq = DSQ_RT_INTERACTIVE; dsq <= DSQ_BATCH_BG; dsq++) {
        struct task_struct *head = scx_bpf_dsq_peek(dsq);
        if (!head)
            continue;
        struct j313_task_ctx *tctx = bpf_task_storage_get(&task_ctx_map, head, 0, 0);
        if (tctx && j313_waited(now, tctx->enqueued_ns, J313_STARVE_NS))
            mask |= 1U << dsq;
    }
    return mask;
}

/* Move the first task in dsq that may run on cpu to it.  pinned skips tasks
 * the other cluster could run (move_to_local would take an E-capable head onto
 * a P-core); overdue skips those that waited under J313_OVERDUE_NS. */
static __always_inline bool move_matching_to_local(__u64 dsq, s32 cpu, bool pinned,
                                                   bool overdue, __u64 now)
{
    struct task_struct *p;
    bool p_side = is_p_core(cpu);
    bpf_for_each(scx_dsq, p, dsq, 0) {
        if (!bpf_cpumask_test_cpu(cpu, p->cpus_ptr))
            continue;
        if (pinned && (p_side ? can_run_e(p) : can_run_p(p)))
            continue;
        if (overdue) {
            struct j313_task_ctx *tctx = bpf_task_storage_get(&task_ctx_map, p, 0, 0);
            if (!tctx || !j313_waited(now, tctx->enqueued_ns, J313_OVERDUE_NS))
                continue;
        }
        if (scx_bpf_dsq_move(BPF_FOR_EACH_ITER, p, SCX_DSQ_LOCAL, 0))
            return true;
    }
    return false;
}

static __always_inline void count_dispatch(struct j313_stats *st, __u64 dsq, s32 cpu, bool pinned)
{
    if (!st)
        return;
    /* The bpf_for_each loop in move_matching_to_local widens dsq to an
     * unbounded scalar, so the caller's range check no longer reaches here and
     * the verifier rejects the load (exit 78, f130).  barrier_var stops clang
     * folding this second check into it. */
    __u64 idx = dsq - DSQ_RT_INTERACTIVE;
    barrier_var(idx);
    if (idx < CLS_COUNT)
        st->dispatches[idx]++;
    if (pinned)
        st->affinity_fallbacks++;
    else if (dsq == DSQ_BATCH_BG && is_p_core(cpu))
        st->p_spills++;
}

void BPF_STRUCT_OPS(j313_dispatch, s32 cpu, struct task_struct *prev)
{
    __u32 zero = 0;
    __u64 now = bpf_ktime_get_ns();
    struct j313_policy *pol = bpf_map_lookup_elem(&policy_map, &zero);
    struct j313_stats *st = get_stats();
    __u32 reg = effective_regime(pol, now);
    bool spill = allow_p_spill(pol, now);

    __u32 order[J313_NR_ORDER];
    __u32 n = j313_dispatch_order(is_p_core(cpu), reg, spill, starved_dsqs(now), order);
    __u32 i;

    if (cpu >= 0 && cpu < J313_NR_CPUS && j313_rescue_due(now, rescue_scan_ns[cpu])) {
        rescue_scan_ns[cpu] = now;
        for (i = 0; i < J313_NR_ORDER; i++) {
            if (i >= n)
                break;
            __u64 dsq = order[i] & J313_DSQ_MASK;
            bool pinned = order[i] & J313_PINNED_ONLY;
            if (move_matching_to_local(dsq, cpu, pinned, true, now)) {
                if (st)
                    st->starve_boosts++;
                count_dispatch(st, dsq, cpu, pinned);
                return;
            }
        }
    }

    for (i = 0; i < J313_NR_ORDER; i++) {
        if (i >= n)
            break;
        __u64 dsq = order[i] & J313_DSQ_MASK;
        bool pinned = order[i] & J313_PINNED_ONLY;
        if (dsq < DSQ_RT_INTERACTIVE || dsq > DSQ_BATCH_BG)
            continue;
        if (pinned ? move_matching_to_local(dsq, cpu, true, false, now)
                   : scx_bpf_dsq_move_to_local(dsq)) {
            count_dispatch(st, dsq, cpu, pinned);
            return;
        }
    }
}

void BPF_STRUCT_OPS(j313_running, struct task_struct *p)
{
    __u32 zero = 0;
    __u64 now = bpf_ktime_get_ns();
    struct j313_task_ctx *tctx = bpf_task_storage_get(&task_ctx_map, p, 0, 0);
    struct j313_stats *st = get_stats();
    __u32 cls = CLS_NORMAL;

    if (tctx) {
        cls = tctx->cls < CLS_COUNT ? tctx->cls : CLS_NORMAL;
        if (tctx->enqueued_ns && now >= tctx->enqueued_ns) {
            record_wake_lat(st, now - tctx->enqueued_ns);
            tctx->enqueued_ns = 0;
        }
        tctx->slice_ns = p->scx.slice;
    }

    if (cls < CLS_COUNT && vtime_before(vtime_now[cls], p->scx.dsq_vtime))
        vtime_now[cls] = p->scx.dsq_vtime;

    /* Stage 4 cpuperf hinting via policy_map. */
    struct j313_policy *pol = bpf_map_lookup_elem(&policy_map, &zero);
    bool fresh = policy_is_fresh(pol, now);
    s32 cpu = scx_bpf_task_cpu(p);
    __u32 perf = j313_cpuperf(is_p_core(cpu), cls, fresh ? pol->e_cap_hint : 0,
                              fresh ? pol->p_cap_hint : 0);
    if (cpu >= 0 && cpu < J313_NR_CPUS && cpuperf_now[cpu] != perf) {
        cpuperf_now[cpu] = perf;
        scx_bpf_cpuperf_set(cpu, perf);
    }
}

void BPF_STRUCT_OPS(j313_stopping, struct task_struct *p, bool runnable)
{
    struct j313_task_ctx *tctx = bpf_task_storage_get(&task_ctx_map, p, 0, 0);
    __u64 granted = tctx ? tctx->slice_ns : J313_SLICE_DFL_NS;
    scx_bpf_task_set_dsq_vtime(p, p->scx.dsq_vtime +
                                  j313_charge(granted, p->scx.slice, p->scx.weight));
}

void BPF_STRUCT_OPS(j313_exit_task, struct task_struct *p, struct scx_exit_task_args *args)
{
    /* Evict exiting thread-group leader from class_map so PID reuse never misclassifies. */
    if (p->pid == p->tgid) {
        __u32 tgid = p->tgid;
        bpf_map_delete_elem(&class_map, &tgid);
    }
}

s32 BPF_STRUCT_OPS_SLEEPABLE(j313_init)
{
    s32 err;
    err = scx_bpf_create_dsq(DSQ_RT_INTERACTIVE, -1);
    if (err) return err;
    err = scx_bpf_create_dsq(DSQ_COMPOSITOR, -1);
    if (err) return err;
    err = scx_bpf_create_dsq(DSQ_FOCUSED, -1);
    if (err) return err;
    err = scx_bpf_create_dsq(DSQ_NORMAL, -1);
    if (err) return err;
    err = scx_bpf_create_dsq(DSQ_BATCH_BG, -1);
    return err;
}

void BPF_STRUCT_OPS(j313_exit, struct scx_exit_info *ei)
{
    __u32 zero = 0;
    struct j313_exit_state *es = bpf_map_lookup_elem(&exit_map, &zero);
    if (!es || !ei)
        return;
    es->kind = ei->kind;
    es->exit_cpu = ei->exit_cpu;
    es->exit_code = ei->exit_code;
    if (ei->reason)
        bpf_probe_read_kernel_str(es->reason, sizeof(es->reason), ei->reason);
}

/* Full system-wide attachment (Stage 2+). */
SEC(".struct_ops.link")
struct sched_ext_ops j313_ops = {
    .select_cpu = (void *)j313_select_cpu,
    .enqueue    = (void *)j313_enqueue,
    .dispatch   = (void *)j313_dispatch,
    .running    = (void *)j313_running,
    .stopping   = (void *)j313_stopping,
    .exit_task  = (void *)j313_exit_task,
    .init       = (void *)j313_init,
    .exit       = (void *)j313_exit,
    .flags      = SCX_OPS_KEEP_BUILTIN_IDLE,
    .timeout_ms = J313_WATCHDOG_MS,
    .name       = "j313_sched",
};

/* Partial opt-in attachment (Stage 1 containment: --partial). */
SEC(".struct_ops.link")
struct sched_ext_ops j313_ops_partial = {
    .select_cpu = (void *)j313_select_cpu,
    .enqueue    = (void *)j313_enqueue,
    .dispatch   = (void *)j313_dispatch,
    .running    = (void *)j313_running,
    .stopping   = (void *)j313_stopping,
    .exit_task  = (void *)j313_exit_task,
    .init       = (void *)j313_init,
    .exit       = (void *)j313_exit,
    .flags      = SCX_OPS_KEEP_BUILTIN_IDLE | SCX_OPS_SWITCH_PARTIAL,
    .timeout_ms = J313_WATCHDOG_MS,
    .name       = "j313_sched_partial",
};

char _license[] SEC("license") = "GPL";
