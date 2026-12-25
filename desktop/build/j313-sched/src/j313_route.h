#ifndef J313_ROUTE_H
#define J313_ROUTE_H

#include "j313_abi.h"

#ifdef __BPF__
#define J313_INLINE static __always_inline
#else
#define J313_INLINE static inline
#endif

#define J313_DSQ_MASK    0xFFU
#define J313_PINNED_ONLY 0x100U
#define J313_NR_ORDER    8U

#define J313_CPUPERF_ONE 1024U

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

J313_INLINE __u32 j313_dispatch_order(__u32 is_p, __u32 reg, __u32 spill,
                                      __u32 starved, __u32 out[J313_NR_ORDER])
{
    __u32 base[J313_NR_ORDER];
    __u32 n = 0, k = 0, i;
    if (is_p) {
        base[n++] = DSQ_RT_INTERACTIVE;
        base[n++] = DSQ_COMPOSITOR;
        base[n++] = DSQ_FOCUSED;
        base[n++] = DSQ_NORMAL | (reg < REGIME_HOT_STRESS ? 0U : J313_PINNED_ONLY);
        base[n++] = DSQ_BATCH_BG | (spill ? 0U : J313_PINNED_ONLY);
    } else {
        base[n++] = DSQ_RT_INTERACTIVE;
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

J313_INLINE __u64 j313_slice_ns(__u32 cls, __u64 batch_slice)
{
    switch (cls) {
    case CLS_RT_INTERACTIVE: return 2000000ULL;
    case CLS_COMPOSITOR:     return 3000000ULL;
    case CLS_BATCH_BG:       return batch_slice;
    default:                 return J313_SLICE_DFL_NS;
    }
}

J313_INLINE __u64 j313_class_vtime(__u64 vtime, __u32 old_cls, __u32 cls, __u64 base)
{
    return old_cls == cls ? vtime : base;
}

J313_INLINE __u64 j313_enqueue_vtime(__u64 vtime, __u64 base, __u64 slice)
{
    __u64 floor = base - slice;
    return (!vtime || (__s64)(vtime - floor) < 0) ? floor : vtime;
}

J313_INLINE __u64 j313_charge(__u64 granted, __u64 left, __u32 weight)
{
    __u64 used = granted > left ? granted - left : 0;
    return used * 100ULL / (weight ? weight : 100);
}

J313_INLINE __u32 j313_waited(__u64 now, __u64 since, __u64 ns)
{
    return since && now > since && now - since > ns;
}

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

#endif
