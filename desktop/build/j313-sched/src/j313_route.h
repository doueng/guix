/* Pure enqueue routing and dispatch drain order for j313_sched.
 *
 * j313_sched.bpf.c calls these with values it read from the kernel; the
 * host deterministic simulation (src/sched_sim_test.zig) calls the very same
 * functions under a model of sched_ext's DSQ semantics, so the starvation
 * properties it checks are properties of the shipped policy.
 * No kernel helpers here: plain integer logic only.
 */
#ifndef J313_ROUTE_H
#define J313_ROUTE_H

#include "j313_abi.h"

#ifdef __BPF__
#define J313_INLINE static __always_inline
#else
#define J313_INLINE static inline
#endif

/* Drain-order entries are a DSQ id, optionally restricted to tasks that
 * cannot run on the other cluster.  A cluster that skips a DSQ for thermal or
 * latency reasons still owes its own pinned tasks there: nobody else can run
 * them, and leaving them is what tripped the 5 s runnable-task watchdog. */
#define J313_DSQ_MASK    0xFFU
#define J313_PINNED_ONLY 0x100U
#define J313_NR_ORDER    8U

#define J313_CPUPERF_ONE 1024U /* SCX_CPUPERF_ONE */

/* Which DSQ ops.enqueue inserts a task of class cls into.  Not
 * SCX_DSQ_GLOBAL for pinned tasks: balance_one drains it ahead of
 * ops.dispatch, so pinned batch hogs there outrank every class. */
J313_INLINE __u32 j313_enqueue_dsq(__u32 cls)
{
    switch (cls) {
    case CLS_RT_INTERACTIVE: return DSQ_RT_INTERACTIVE;
    case CLS_COMPOSITOR:     return DSQ_COMPOSITOR;
    case CLS_FOCUSED:        return DSQ_FOCUSED;
    case CLS_BATCH_BG:       return DSQ_BATCH_BG;
    default:                 return DSQ_NORMAL;
    }
}

/* ops.dispatch drain order for a CPU; writes up to J313_NR_ORDER entries into
 * out and returns how many.  starved has bit (1 << dsq) set for every DSQ whose
 * head has waited longer than J313_STARVE_NS; those entries move to the front
 * (in their usual order) because strict class priority alone lets a steady
 * higher class outwait the watchdog. */
J313_INLINE __u32 j313_dispatch_order(__u32 is_p, __u32 reg, __u32 spill,
                                      __u32 starved, __u32 out[J313_NR_ORDER])
{
    __u32 base[J313_NR_ORDER];
    __u32 n = 0, k = 0, i;
    if (is_p) {
        base[n++] = DSQ_RT_INTERACTIVE;
        base[n++] = DSQ_COMPOSITOR;
        base[n++] = DSQ_FOCUSED;
        /* Firestorm takes E-capable NORMAL in cool/warm (only restricted in
         * hot-stress) and E-capable BATCH_BG whenever P-spill is active. */
        base[n++] = DSQ_NORMAL | (reg < REGIME_HOT_STRESS ? 0U : J313_PINNED_ONLY);
        base[n++] = DSQ_BATCH_BG | (spill ? 0U : J313_PINNED_ONLY);
    } else {
        base[n++] = DSQ_RT_INTERACTIVE;
        /* E-pinned COMPOSITOR/FOCUSED keep their class rank here; E-capable
         * ones are left for Firestorm until NORMAL and BATCH_BG are empty. */
        base[n++] = DSQ_COMPOSITOR | J313_PINNED_ONLY;
        base[n++] = DSQ_FOCUSED | J313_PINNED_ONLY;
        base[n++] = DSQ_NORMAL;
        base[n++] = DSQ_BATCH_BG;
        base[n++] = DSQ_FOCUSED;
        base[n++] = DSQ_COMPOSITOR;
    }
    for (i = 0; i < J313_NR_ORDER; i++)
        if (i < n && (starved & (1U << (base[i] & J313_DSQ_MASK))))
            out[k++] = base[i];
    for (i = 0; i < J313_NR_ORDER; i++)
        if (i < n && !(starved & (1U << (base[i] & J313_DSQ_MASK))))
            out[k++] = base[i];
    return k;
}

/* Slice granted to class cls; batch_slice is policy_map's. */
J313_INLINE __u64 j313_slice_ns(__u32 cls, __u64 batch_slice)
{
    switch (cls) {
    case CLS_RT_INTERACTIVE: return 2000000ULL;
    case CLS_COMPOSITOR:     return 3000000ULL;
    case CLS_BATCH_BG:       return batch_slice;
    default:                 return J313_SLICE_DFL_NS;
    }
}

/* A task's vtime after it is classified as cls.  Every class runs its own
 * clock (COMPOSITOR's is wall time), so a vtime carried across a class change
 * can sit hours ahead of the new DSQ and never reach its head. */
J313_INLINE __u64 j313_class_vtime(__u64 vtime, __u32 old_cls, __u32 cls, __u64 base)
{
    return old_cls == cls ? vtime : base;
}

/* Sleepers keep at most one slice of credit behind the class clock. */
J313_INLINE __u64 j313_enqueue_vtime(__u64 vtime, __u64 base, __u64 slice)
{
    __u64 floor = base - slice;
    return (!vtime || (__s64)(vtime - floor) < 0) ? floor : vtime;
}

/* vtime owed for a stint that was granted `granted` ns and stopped with `left`. */
J313_INLINE __u64 j313_charge(__u64 granted, __u64 left, __u32 weight)
{
    __u64 used = granted > left ? granted - left : 0;
    return used * 100ULL / (weight ? weight : 100);
}

/* Whether a task enqueued at `since` (0 = not waiting) has waited over `ns`. */
J313_INLINE __u32 j313_waited(__u64 now, __u64 since, __u64 ns)
{
    return since && now > since && now - since > ns;
}

/* The class clock stands still while clamped sleepers keep a DSQ busy, so a
 * waiter ahead of it is overtaken without bound, and starved DSQs are found by
 * their head alone.  Each CPU therefore looks past the head for overdue tasks,
 * at a bounded rate so a backlog cannot crowd out the interactive classes. */
J313_INLINE __u32 j313_rescue_due(__u64 now, __u64 last_scan)
{
    return now - last_scan >= J313_RESCUE_SCAN_NS;
}

/* cpuperf target for a task of class cls.  The kernel keeps a CPU's last
 * target, so an uncapped task has to ask for full speed. */
J313_INLINE __u32 j313_cpuperf(__u32 is_p, __u32 cls, __u32 e_cap, __u32 p_cap)
{
    __u32 cap = is_p ? (cls >= CLS_NORMAL ? p_cap : 0)
                     : (cls == CLS_BATCH_BG ? e_cap : 0);
    return cap && cap < J313_CPUPERF_ONE ? cap : J313_CPUPERF_ONE;
}

#endif /* J313_ROUTE_H */
