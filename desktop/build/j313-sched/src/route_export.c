#include "j313_route.h"

__u32 j313x_enqueue_dsq(__u32 cls)
{
    return j313_enqueue_dsq(cls);
}

__u32 j313x_dispatch_order(__u32 is_p, __u32 reg, __u32 spill, __u32 starved, __u32 *out)
{
    return j313_dispatch_order(is_p, reg, spill, starved, out);
}

__u64 j313x_slice_ns(__u32 cls, __u64 batch_slice)
{
    return j313_slice_ns(cls, batch_slice);
}

__u64 j313x_class_vtime(__u64 vtime, __u32 old_cls, __u32 cls, __u64 base)
{
    return j313_class_vtime(vtime, old_cls, cls, base);
}

__u64 j313x_enqueue_vtime(__u64 vtime, __u64 base, __u64 slice)
{
    return j313_enqueue_vtime(vtime, base, slice);
}

__u64 j313x_charge(__u64 granted, __u64 left, __u32 weight)
{
    return j313_charge(granted, left, weight);
}

__u32 j313x_waited(__u64 now, __u64 since, __u64 ns)
{
    return j313_waited(now, since, ns);
}

__u32 j313x_rescue_due(__u64 now, __u64 last_scan)
{
    return j313_rescue_due(now, last_scan);
}

__u32 j313x_cpuperf(__u32 is_p, __u32 cls, __u32 e_cap, __u32 p_cap)
{
    return j313_cpuperf(is_p, cls, e_cap, p_cap);
}

__u32 j313x_util_decay(__u32 prev, __u64 idle_ns)
{
    return j313_util_decay(prev, idle_ns);
}

__u32 j313x_util_update(__u32 prev, __u64 run_ns, __u64 idle_ns)
{
    return j313_util_update(prev, run_ns, idle_ns);
}

__u32 j313x_cpuperf_scaled(__u32 is_p, __u32 cls, __u32 e_cap, __u32 p_cap, __u32 util)
{
    return j313_cpuperf_scaled(is_p, cls, e_cap, p_cap, util);
}
