/* Non-inline exports of j313_route.h for the host simulation (sched_sim_test.zig). */
#include "j313_route.h"

__u32 j313x_enqueue_dsq(__u32 cls)
{
    return j313_enqueue_dsq(cls);
}

__u32 j313x_dispatch_order(__u32 is_p, __u32 reg, __u32 spill, __u32 starved, __u32 *out)
{
    return j313_dispatch_order(is_p, reg, spill, starved, out);
}
