#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/perf_event.h>
#include <math.h>
#include <sched.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

/*
 * KRAFT Prototype A: Native AArch64 One-Shot Delimited Stack-Switching
 * Algebraic Effect Engine & Hardware PMU Benchmark Suite (Apple M1 / Asahi Linux).
 *
 * Implements CompCertFX-style one-shot delimited continuations:
 *   - Dedicated 16 KiB fiber stack + 16 KiB PROT_NONE hardware guard page
 *     (matching Apple M1's native 16 KiB hardware page size).
 *     NOTE: 16 KiB fiber stacks are safe for pure Zig/Malm effect kernels; C/Mesa/glibc
 *     foreign calls require switching to the OS/system stack (as in OCaml 5 / Go).
 *   - Zero heap allocations and zero stack copies per perform/resume.
 *   - Affine one-shot linearity check (CONT_SUSPENDED -> CONT_RESUMED);
 *     attempting a second resume deterministically returns KRAFT_ERR_DOUBLE_RESUME.
 *   - Hardware PMU counters (cycles, instructions, branches, branch-misses) read directly
 *     via perf_event_open(exclude_kernel=1) on apple_firestorm_pmu & apple_icestorm_pmu.
 *   - Compares three AArch64 transfer lowerings in BOTH tight loops AND 8-frame outer-return
 *     call stacks (directly measuring Return Address Stack corruption & balance):
 *       1) bl + ret       : naive AAPCS64 swap (22 mem ops full / 14 int)
 *       2) bl + br x16    : fast in tight loops, but leaks 2 RAS pushes/op on outer returns!
 *       3) adr x30; b+br  : RAS-balanced lowering (0 pushes, 0 pops; 0 outer-return corruption!)
 */

typedef struct __attribute__((aligned(64))) KraftCtx {
    uint64_t x19, x20; /* offset   0 */
    uint64_t x21, x22; /* offset  16 */
    uint64_t x23, x24; /* offset  32 */
    uint64_t x25, x26; /* offset  48 */
    uint64_t x27, x28; /* offset  64 */
    uint64_t x29, x30; /* offset  80 (FP, LR) */
    uint64_t sp;       /* offset  96 */
    uint64_t d8,  d9;  /* offset 104 */
    uint64_t d10, d11; /* offset 120 */
    uint64_t d12, d13; /* offset 136 */
    uint64_t d14, d15; /* offset 152 */
    uint64_t _pad[3];  /* pad to 192 B (3 * 64 B) */
} KraftCtx;

_Static_assert(offsetof(KraftCtx, x19) == 0,   "x19 offset mismatch");
_Static_assert(offsetof(KraftCtx, x29) == 80,  "x29 offset mismatch");
_Static_assert(offsetof(KraftCtx, sp)  == 96,  "sp offset mismatch");
_Static_assert(offsetof(KraftCtx, d8)  == 104, "d8 offset mismatch");
_Static_assert(offsetof(KraftCtx, d15) == 160, "d15 offset mismatch");

enum {
    CONT_IDLE      = 0,
    CONT_SUSPENDED = 1,
    CONT_RESUMED   = 2,
    CONT_FINISHED  = 3,
};

enum {
    STATUS_PERFORM = 1,
    STATUS_DONE    = 2,
};

enum {
    KRAFT_OK                = 0,
    KRAFT_ERR_DOUBLE_RESUME = -1,
};

enum {
    EFF_STEP_HASH = 1,
    EFF_CHECK_FP  = 2,
};

enum {
    ABI_FULL_RET = 0,
    ABI_FULL_BR  = 1,
    ABI_INT_RET  = 2,
    ABI_INT_BR   = 3,
};

typedef struct KraftFiber KraftFiber;
typedef uint64_t (*KraftEntryFn)(KraftFiber *fiber, uint64_t arg);

struct KraftFiber {
    KraftCtx  handler_ctx;
    KraftCtx  fiber_ctx;
    void     *mmap_base;
    size_t    mmap_len;
    uintptr_t stack_low;
    uintptr_t stack_high;
    uint32_t  eff_tag;
    uint32_t  abi_mode;
    uint64_t  eff_payload;
    uint64_t  result;
    uint64_t  cont_state;
    uint64_t  cont_gen;
    uintptr_t observed_sp;
};

typedef struct KraftCont {
    KraftFiber *fiber;
    uint64_t    expected_gen;
    int         consumed;
} KraftCont;

extern uint64_t kraft_swap_full_ret(KraftCtx *from, const KraftCtx *to, uint64_t val);
extern uint64_t kraft_swap_full_br(KraftCtx *from, const KraftCtx *to, uint64_t val);
extern uint64_t kraft_swap_int_ret(KraftCtx *from, const KraftCtx *to, uint64_t val);
extern uint64_t kraft_swap_int_br(KraftCtx *from, const KraftCtx *to, uint64_t val);
extern void     kraft_fiber_trampoline(void);

void kraft_fiber_finish(KraftFiber *f, uint64_t ret) {
    f->result = ret;
    f->cont_state = CONT_FINISHED;
    switch (f->abi_mode) {
        case ABI_FULL_RET: (void)kraft_swap_full_ret(&f->fiber_ctx, &f->handler_ctx, STATUS_DONE); break;
        case ABI_FULL_BR:  (void)kraft_swap_full_br(&f->fiber_ctx,  &f->handler_ctx, STATUS_DONE); break;
        case ABI_INT_RET:  (void)kraft_swap_int_ret(&f->fiber_ctx,  &f->handler_ctx, STATUS_DONE); break;
        default:           (void)kraft_swap_int_br(&f->fiber_ctx,   &f->handler_ctx, STATUS_DONE); break;
    }
    __builtin_trap();
}

__asm__(
    ".text\n"
    ".balign 64\n"
    ".global kraft_swap_full_ret\n"
    ".type kraft_swap_full_ret, %function\n"
    "kraft_swap_full_ret:\n"
    "    stp x19, x20, [x0, #0]\n"
    "    stp x21, x22, [x0, #16]\n"
    "    stp x23, x24, [x0, #32]\n"
    "    stp x25, x26, [x0, #48]\n"
    "    stp x27, x28, [x0, #64]\n"
    "    stp x29, x30, [x0, #80]\n"
    "    mov x9, sp\n"
    "    str x9,       [x0, #96]\n"
    "    stp d8,  d9,  [x0, #104]\n"
    "    stp d10, d11, [x0, #120]\n"
    "    stp d12, d13, [x0, #136]\n"
    "    stp d14, d15, [x0, #152]\n"
    "    ldp x19, x20, [x1, #0]\n"
    "    ldp x21, x22, [x1, #16]\n"
    "    ldp x23, x24, [x1, #32]\n"
    "    ldp x25, x26, [x1, #48]\n"
    "    ldp x27, x28, [x1, #64]\n"
    "    ldp x29, x30, [x1, #80]\n"
    "    ldr x9,       [x1, #96]\n"
    "    mov sp, x9\n"
    "    ldp d8,  d9,  [x1, #104]\n"
    "    ldp d10, d11, [x1, #120]\n"
    "    ldp d12, d13, [x1, #136]\n"
    "    ldp d14, d15, [x1, #152]\n"
    "    mov x0, x2\n"
    "    ret\n"
    ".size kraft_swap_full_ret, .-kraft_swap_full_ret\n"

    ".balign 64\n"
    ".global kraft_swap_full_br\n"
    ".type kraft_swap_full_br, %function\n"
    "kraft_swap_full_br:\n"
    "    stp x19, x20, [x0, #0]\n"
    "    stp x21, x22, [x0, #16]\n"
    "    stp x23, x24, [x0, #32]\n"
    "    stp x25, x26, [x0, #48]\n"
    "    stp x27, x28, [x0, #64]\n"
    "    stp x29, x30, [x0, #80]\n"
    "    mov x9, sp\n"
    "    str x9,       [x0, #96]\n"
    "    stp d8,  d9,  [x0, #104]\n"
    "    stp d10, d11, [x0, #120]\n"
    "    stp d12, d13, [x0, #136]\n"
    "    stp d14, d15, [x0, #152]\n"
    "    ldp x19, x20, [x1, #0]\n"
    "    ldp x21, x22, [x1, #16]\n"
    "    ldp x23, x24, [x1, #32]\n"
    "    ldp x25, x26, [x1, #48]\n"
    "    ldp x27, x28, [x1, #64]\n"
    "    ldp x29, x16, [x1, #80]\n"
    "    ldr x9,       [x1, #96]\n"
    "    mov sp, x9\n"
    "    ldp d8,  d9,  [x1, #104]\n"
    "    ldp d10, d11, [x1, #120]\n"
    "    ldp d12, d13, [x1, #136]\n"
    "    ldp d14, d15, [x1, #152]\n"
    "    mov x0, x2\n"
    "    br  x16\n"
    ".size kraft_swap_full_br, .-kraft_swap_full_br\n"

    ".balign 64\n"
    ".global kraft_swap_int_ret\n"
    ".type kraft_swap_int_ret, %function\n"
    "kraft_swap_int_ret:\n"
    "    stp x19, x20, [x0, #0]\n"
    "    stp x21, x22, [x0, #16]\n"
    "    stp x23, x24, [x0, #32]\n"
    "    stp x25, x26, [x0, #48]\n"
    "    stp x27, x28, [x0, #64]\n"
    "    stp x29, x30, [x0, #80]\n"
    "    mov x9, sp\n"
    "    str x9,       [x0, #96]\n"
    "    ldp x19, x20, [x1, #0]\n"
    "    ldp x21, x22, [x1, #16]\n"
    "    ldp x23, x24, [x1, #32]\n"
    "    ldp x25, x26, [x1, #48]\n"
    "    ldp x27, x28, [x1, #64]\n"
    "    ldp x29, x30, [x1, #80]\n"
    "    ldr x9,       [x1, #96]\n"
    "    mov sp, x9\n"
    "    mov x0, x2\n"
    "    ret\n"
    ".size kraft_swap_int_ret, .-kraft_swap_int_ret\n"

    ".balign 64\n"
    ".global kraft_swap_int_br\n"
    ".type kraft_swap_int_br, %function\n"
    "kraft_swap_int_br:\n"
    "    stp x19, x20, [x0, #0]\n"
    "    stp x21, x22, [x0, #16]\n"
    "    stp x23, x24, [x0, #32]\n"
    "    stp x25, x26, [x0, #48]\n"
    "    stp x27, x28, [x0, #64]\n"
    "    stp x29, x30, [x0, #80]\n"
    "    mov x9, sp\n"
    "    str x9,       [x0, #96]\n"
    "    ldp x19, x20, [x1, #0]\n"
    "    ldp x21, x22, [x1, #16]\n"
    "    ldp x23, x24, [x1, #32]\n"
    "    ldp x25, x26, [x1, #48]\n"
    "    ldp x27, x28, [x1, #64]\n"
    "    ldp x29, x16, [x1, #80]\n"
    "    ldr x9,       [x1, #96]\n"
    "    mov sp, x9\n"
    "    mov x0, x2\n"
    "    br  x16\n"
    ".size kraft_swap_int_br, .-kraft_swap_int_br\n"

    ".balign 64\n"
    ".global kraft_fiber_trampoline\n"
    ".type kraft_fiber_trampoline, %function\n"
    "kraft_fiber_trampoline:\n"
    "    mov x1, x0\n"
    "    mov x0, x20\n"
    "    blr x19\n"
    "    mov x1, x0\n"
    "    mov x0, x20\n"
    "    bl kraft_fiber_finish\n"
    "    brk #0\n"
    ".size kraft_fiber_trampoline, .-kraft_fiber_trampoline\n"
);

/*
 * RAS-balanced call-site lowering: uses `adr x30, 1f; b kraft_swap_*_br` instead of `bl`.
 * Zero RAS pushes and zero RAS pops per context switch -> enclosing function returns
 * stay 100% aligned on Firestorm/Icestorm's hardware Return Address Stack!
 */
static inline __attribute__((always_inline)) uint64_t kraft_swap_full_adr_b(KraftCtx *from, const KraftCtx *to, uint64_t val) {
    register uint64_t r0 __asm__("x0") = (uint64_t)(uintptr_t)from;
    register uint64_t r1 __asm__("x1") = (uint64_t)(uintptr_t)to;
    register uint64_t r2 __asm__("x2") = val;
    __asm__ volatile(
        "adr x30, 1f\n\t"
        "b   kraft_swap_full_br\n"
        "1:\n"
        : "+r"(r0), "+r"(r1), "+r"(r2)
        :
        : "x3", "x4", "x5", "x6", "x7", "x8", "x9", "x10",
          "x11", "x12", "x13", "x14", "x15", "x16", "x17", "x18", "x30",
          "v0", "v1", "v2", "v3", "v4", "v5", "v6", "v7",
          "v16", "v17", "v18", "v19", "v20", "v21", "v22", "v23",
          "v24", "v25", "v26", "v27", "v28", "v29", "v30", "v31",
          "cc", "memory"
    );
    return r0;
}

static inline __attribute__((always_inline)) uint64_t kraft_swap_int_adr_b(KraftCtx *from, const KraftCtx *to, uint64_t val) {
    register uint64_t r0 __asm__("x0") = (uint64_t)(uintptr_t)from;
    register uint64_t r1 __asm__("x1") = (uint64_t)(uintptr_t)to;
    register uint64_t r2 __asm__("x2") = val;
    __asm__ volatile(
        "adr x30, 1f\n\t"
        "b   kraft_swap_int_br\n"
        "1:\n"
        : "+r"(r0), "+r"(r1), "+r"(r2)
        :
        : "x3", "x4", "x5", "x6", "x7", "x8", "x9", "x10",
          "x11", "x12", "x13", "x14", "x15", "x16", "x17", "x18", "x30",
          "v0", "v1", "v2", "v3", "v4", "v5", "v6", "v7",
          "v16", "v17", "v18", "v19", "v20", "v21", "v22", "v23",
          "v24", "v25", "v26", "v27", "v28", "v29", "v30", "v31",
          "cc", "memory"
    );
    return r0;
}

static int kraft_fiber_alloc(KraftFiber *f, uint32_t abi_mode) {
    memset(f, 0, sizeof(*f));
    long page = sysconf(_SC_PAGESIZE);
    if (page < 4096) page = 16384;
    size_t stack_bytes = 16384;
    if ((size_t)page > stack_bytes) stack_bytes = (size_t)page;
    size_t guard_bytes = (size_t)page;
    size_t total = guard_bytes + stack_bytes;

    void *mem = mmap(NULL, total, PROT_READ | PROT_WRITE,
                     MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (mem == MAP_FAILED) return -1;
    if (mprotect(mem, guard_bytes, PROT_NONE) != 0) {
        munmap(mem, total);
        return -1;
    }

    f->mmap_base  = mem;
    f->mmap_len   = total;
    f->stack_low  = (uintptr_t)mem + guard_bytes;
    f->stack_high = (uintptr_t)mem + total;
    f->abi_mode   = abi_mode;
    return 0;
}

static void kraft_fiber_free(KraftFiber *f) {
    if (f->mmap_base) {
        munmap(f->mmap_base, f->mmap_len);
        f->mmap_base = NULL;
    }
}

static inline void kraft_fiber_reset(KraftFiber *f, KraftEntryFn entry) {
    memset(&f->fiber_ctx, 0, sizeof(f->fiber_ctx));
    f->fiber_ctx.x19 = (uint64_t)(uintptr_t)entry;
    f->fiber_ctx.x20 = (uint64_t)(uintptr_t)f;
    f->fiber_ctx.x29 = 0;
    f->fiber_ctx.x30 = (uint64_t)(uintptr_t)kraft_fiber_trampoline;
    f->fiber_ctx.sp  = (uint64_t)(f->stack_high & ~(uintptr_t)15);
    f->cont_state    = CONT_IDLE;
    f->cont_gen     += 1;
    f->result        = 0;
}

#define DEFINE_EFFECT_OPS(SUFFIX, SWAP_FN)                                              \
static inline __attribute__((always_inline)) uint64_t kraft_perform_##SUFFIX(KraftFiber *f, uint32_t tag, uint64_t p) { \
    f->eff_tag     = tag;                                                               \
    f->eff_payload = p;                                                                 \
    f->cont_state  = CONT_SUSPENDED;                                                    \
    f->cont_gen   += 1;                                                                 \
    return SWAP_FN(&f->fiber_ctx, &f->handler_ctx, STATUS_PERFORM);                     \
}                                                                                       \
static inline __attribute__((always_inline)) int kraft_resume_##SUFFIX(KraftCont *k, uint64_t reply, uint64_t *st) {   \
    KraftFiber *f = k->fiber;                                                           \
    if (__builtin_expect(k->consumed ||                                                 \
                         f->cont_state != CONT_SUSPENDED ||                             \
                         f->cont_gen != k->expected_gen, 0)) {                          \
        return KRAFT_ERR_DOUBLE_RESUME;                                                 \
    }                                                                                   \
    k->consumed   = 1;                                                                  \
    f->cont_state = CONT_RESUMED;                                                       \
    *st           = SWAP_FN(&f->handler_ctx, &f->fiber_ctx, reply);                     \
    return KRAFT_OK;                                                                    \
}

DEFINE_EFFECT_OPS(full_ret,   kraft_swap_full_ret)
DEFINE_EFFECT_OPS(full_br,    kraft_swap_full_br)
DEFINE_EFFECT_OPS(full_adr_b, kraft_swap_full_adr_b)
DEFINE_EFFECT_OPS(int_ret,    kraft_swap_int_ret)
DEFINE_EFFECT_OPS(int_br,     kraft_swap_int_br)
DEFINE_EFFECT_OPS(int_adr_b,  kraft_swap_int_adr_b)

static inline uint64_t kraft_start(KraftFiber *f, uint64_t arg) {
    f->cont_state = CONT_RESUMED;
    switch (f->abi_mode) {
        case ABI_FULL_RET: return kraft_swap_full_ret(&f->handler_ctx, &f->fiber_ctx, arg);
        case ABI_FULL_BR:  return kraft_swap_full_adr_b(&f->handler_ctx, &f->fiber_ctx, arg);
        case ABI_INT_RET:  return kraft_swap_int_ret(&f->handler_ctx,  &f->fiber_ctx, arg);
        default:           return kraft_swap_int_adr_b(&f->handler_ctx, &f->fiber_ctx, arg);
    }
}

/* ---------- Hardware PMU (perf_event_open) & Timing ---------- */

static long perf_event_open_sys(struct perf_event_attr *hw_event, pid_t pid,
                                int cpu, int group_fd, unsigned long flags) {
    return syscall(__NR_perf_event_open, hw_event, pid, cpu, group_fd, flags);
}

static long read_sysfs_long(const char *path) {
    FILE *fp = fopen(path, "r");
    if (!fp) return -1;
    long v = -1;
    if (fscanf(fp, "%ld", &v) != 1) v = -1;
    fclose(fp);
    return v;
}

typedef struct PmuSet {
    int  fd_cyc;
    int  fd_ins;
    int  fd_br;
    int  fd_bmiss;
    long pmu_type;
    int  ok;
} PmuSet;

static int open_hw_counter(long pmu_type, uint64_t hw_id, int cpu) {
    struct perf_event_attr pe;
    memset(&pe, 0, sizeof(pe));
    pe.size = sizeof(pe);
    pe.type = PERF_TYPE_HARDWARE;
    pe.config = (pmu_type > 0) ? (((uint64_t)pmu_type << 32) | hw_id) : hw_id;
    pe.disabled = 1;
    pe.exclude_kernel = 1;
    pe.exclude_hv = 1;
    /* pid=0 (calling thread), cpu=target_cpu ensures Apple M1 heterogeneous PMU match */
    int fd = (int)perf_event_open_sys(&pe, 0, cpu, -1, 0);
    if (fd < 0 && pmu_type > 0) {
        /* Fallback for raw cycles/instructions if extended hardware config unavailable */
        memset(&pe, 0, sizeof(pe));
        pe.size = sizeof(pe);
        pe.type = (uint32_t)pmu_type;
        pe.config = (hw_id == PERF_COUNT_HW_CPU_CYCLES) ? 0x02ULL
                  : (hw_id == PERF_COUNT_HW_INSTRUCTIONS) ? 0x8cULL : 0ULL;
        pe.disabled = 1;
        pe.exclude_kernel = 1;
        pe.exclude_hv = 1;
        if (pe.config != 0ULL) {
            fd = (int)perf_event_open_sys(&pe, 0, cpu, -1, 0);
        }
    }
    return fd;
}

static PmuSet pmu_open_for_cpu(int cpu) {
    PmuSet p;
    memset(&p, 0, sizeof(p));
    p.fd_cyc = p.fd_ins = p.fd_br = p.fd_bmiss = -1;
    const char *pmu_path = (cpu >= 4)
        ? "/sys/bus/event_source/devices/apple_firestorm_pmu/type"
        : "/sys/bus/event_source/devices/apple_icestorm_pmu/type";
    p.pmu_type = read_sysfs_long(pmu_path);
    p.fd_cyc   = open_hw_counter(p.pmu_type, PERF_COUNT_HW_CPU_CYCLES, cpu);
    p.fd_ins   = open_hw_counter(p.pmu_type, PERF_COUNT_HW_INSTRUCTIONS, cpu);
    p.fd_br    = open_hw_counter(p.pmu_type, PERF_COUNT_HW_BRANCH_INSTRUCTIONS, cpu);
    p.fd_bmiss = open_hw_counter(p.pmu_type, PERF_COUNT_HW_BRANCH_MISSES, cpu);
    p.ok = (p.fd_cyc >= 0 && p.fd_ins >= 0 && p.fd_br >= 0 && p.fd_bmiss >= 0);
    return p;
}

static void pmu_close(PmuSet *p) {
    if (p->fd_cyc   >= 0) close(p->fd_cyc);
    if (p->fd_ins   >= 0) close(p->fd_ins);
    if (p->fd_br    >= 0) close(p->fd_br);
    if (p->fd_bmiss >= 0) close(p->fd_bmiss);
    p->fd_cyc = p->fd_ins = p->fd_br = p->fd_bmiss = -1;
    p->ok = 0;
}

static inline void pmu_start(const PmuSet *p) {
    if (!p->ok) return;
    ioctl(p->fd_cyc,   PERF_EVENT_IOC_RESET,  0);
    ioctl(p->fd_ins,   PERF_EVENT_IOC_RESET,  0);
    ioctl(p->fd_br,    PERF_EVENT_IOC_RESET,  0);
    ioctl(p->fd_bmiss, PERF_EVENT_IOC_RESET,  0);
    ioctl(p->fd_cyc,   PERF_EVENT_IOC_ENABLE, 0);
    ioctl(p->fd_ins,   PERF_EVENT_IOC_ENABLE, 0);
    ioctl(p->fd_br,    PERF_EVENT_IOC_ENABLE, 0);
    ioctl(p->fd_bmiss, PERF_EVENT_IOC_ENABLE, 0);
}

typedef struct PmuCounts {
    uint64_t cyc, ins, br, bmiss;
} PmuCounts;

static inline PmuCounts pmu_stop(const PmuSet *p) {
    PmuCounts c = {0, 0, 0, 0};
    if (!p->ok) return c;
    ioctl(p->fd_cyc,   PERF_EVENT_IOC_DISABLE, 0);
    ioctl(p->fd_ins,   PERF_EVENT_IOC_DISABLE, 0);
    ioctl(p->fd_br,    PERF_EVENT_IOC_DISABLE, 0);
    ioctl(p->fd_bmiss, PERF_EVENT_IOC_DISABLE, 0);
    if (read(p->fd_cyc,   &c.cyc,   sizeof(c.cyc))   != sizeof(c.cyc))   c.cyc = 0;
    if (read(p->fd_ins,   &c.ins,   sizeof(c.ins))   != sizeof(c.ins))   c.ins = 0;
    if (read(p->fd_br,    &c.br,    sizeof(c.br))    != sizeof(c.br))    c.br = 0;
    if (read(p->fd_bmiss, &c.bmiss, sizeof(c.bmiss)) != sizeof(c.bmiss)) c.bmiss = 0;
    return c;
}

static inline uint64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC_RAW, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static uint64_t read_cntfrq(void) {
    uint64_t v = 0;
    __asm__ volatile("mrs %0, cntfrq_el0" : "=r"(v));
    return v;
}

static uint64_t read_ctr_el0(void) {
    uint64_t v = 0;
    __asm__ volatile("mrs %0, ctr_el0" : "=r"(v));
    return v;
}

static int pin_to_cpu(int cpu) {
    cpu_set_t set;
    CPU_ZERO(&set);
    CPU_SET(cpu, &set);
    if (sched_setaffinity(0, sizeof(set), &set) != 0) return -1;
    sched_yield();
    return sched_getcpu();
}

static long read_khz_fd(int fd) {
    if (fd < 0) return -1;
    char buf[32];
    ssize_t n = pread(fd, buf, sizeof(buf) - 1, 0);
    if (n <= 0) return -1;
    buf[n] = '\0';
    return strtol(buf, NULL, 10);
}

static int open_cpu_khz_fd(int cpu) {
    char path[128];
    snprintf(path, sizeof(path),
             "/sys/devices/system/cpu/cpu%d/cpufreq/scaling_cur_freq", cpu);
    return open(path, O_RDONLY);
}

static long read_cpu_khz(int cpu) {
    int fd = open_cpu_khz_fd(cpu);
    long khz = read_khz_fd(fd);
    if (fd >= 0) close(fd);
    return khz;
}

static long read_cpu_max_khz(int cpu) {
    char path[128];
    snprintf(path, sizeof(path),
             "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", cpu);
    return read_sysfs_long(path);
}

static long ramp_cpu_dvfs(int cpu, uint64_t min_ms, uint64_t max_ms) {
    long max_khz = read_cpu_max_khz(cpu);
    long target_khz = (max_khz > 0) ? (max_khz * 98 / 100) : 0;
    volatile uint64_t acc = 0x123456789abcdef0ULL;
    uint64_t start = now_ns();
    long cur = read_cpu_khz(cpu);
    while (now_ns() - start < max_ms * 1000000ULL) {
        for (int i = 0; i < 65536; i++) {
            acc = acc * 6364136223846793005ULL + 1442695040888963407ULL;
        }
        cur = read_cpu_khz(cpu);
        if (target_khz > 0 && cur >= target_khz && (now_ns() - start) >= min_ms * 1000000ULL) {
            break;
        }
    }
    (void)acc;
    return cur;
}

static int cmp_double(const void *a, const void *b) {
    double da = *(const double *)a;
    double db = *(const double *)b;
    return (da > db) - (da < db);
}

typedef struct Stats {
    double mean, p50, p95, min, max;
    double peak_p50; /* p50 among samples locked at >=98% max MHz (NaN if peak_n == 0) */
    double cyc_p50;  /* TRUE hardware PMU cycles/op median (exclude_kernel=1) */
    double ins_p50;  /* TRUE hardware PMU instructions/op median */
    double br_p50;   /* TRUE hardware PMU branches/op median */
    double bm_p50;   /* TRUE hardware PMU branch-misses/op median */
    int    peak_n;
    int    n_samples;
    int    has_pmu;
} Stats;

static double median_copy(const double *arr, int n) {
    double tmp[64];
    memcpy(tmp, arr, (size_t)n * sizeof(double));
    qsort(tmp, (size_t)n, sizeof(double), cmp_double);
    return tmp[n / 2];
}

static Stats compute_stats_pmu(const double *ns_arr, const double *cyc_arr,
                               const double *ins_arr, const double *br_arr,
                               const double *bm_arr, const double *peak_arr,
                               int n, int peak_n, int has_pmu) {
    double tmp_ns[64], tmp_pk[64];
    memcpy(tmp_ns, ns_arr, (size_t)n * sizeof(double));
    qsort(tmp_ns, (size_t)n, sizeof(double), cmp_double);

    double sum = 0.0;
    for (int i = 0; i < n; i++) sum += tmp_ns[i];
    Stats s;
    s.mean      = sum / (double)n;
    s.min       = tmp_ns[0];
    s.max       = tmp_ns[n - 1];
    s.p50       = tmp_ns[n / 2];
    s.p95       = tmp_ns[(int)((n - 1) * 0.95)];
    s.cyc_p50   = median_copy(cyc_arr, n);
    s.ins_p50   = median_copy(ins_arr, n);
    s.br_p50    = median_copy(br_arr,  n);
    s.bm_p50    = median_copy(bm_arr,  n);
    s.peak_n    = peak_n;
    s.n_samples = n;
    s.has_pmu   = has_pmu;
    if (peak_n > 0) {
        memcpy(tmp_pk, peak_arr, (size_t)peak_n * sizeof(double));
        qsort(tmp_pk, (size_t)peak_n, sizeof(double), cmp_double);
        s.peak_p50 = tmp_pk[peak_n / 2];
    } else {
        s.peak_p50 = NAN;
    }
    return s;
}

/* ---------- Pure Reference & Baselines ---------- */

static inline uint64_t mix_step(uint64_t x) {
    return (x ^ 0x9e3779b97f4a7c15ULL) + 0x517cc1b727220a95ULL;
}

__attribute__((noinline))
static uint64_t direct_handler_fn(uint64_t payload) {
    __asm__ volatile("" : "+r"(payload));
    return mix_step(payload);
}

static uint64_t (*volatile indirect_handler_ptr)(uint64_t) = direct_handler_fn;

/* ---------- Tight-Loop Fiber Entry Functions ---------- */

static uint64_t bench_fiber_full_ret(KraftFiber *f, uint64_t iters) {
    volatile uint64_t local_sentinel = 0;
    f->observed_sp = (uintptr_t)&local_sentinel;
    uint64_t acc = 0x1337c0deULL;
    for (uint64_t i = 0; i < iters; i++) acc = kraft_perform_full_ret(f, EFF_STEP_HASH, acc ^ i);
    return acc;
}

static uint64_t bench_fiber_full_br(KraftFiber *f, uint64_t iters) {
    volatile uint64_t local_sentinel = 0;
    f->observed_sp = (uintptr_t)&local_sentinel;
    uint64_t acc = 0x1337c0deULL;
    for (uint64_t i = 0; i < iters; i++) acc = kraft_perform_full_br(f, EFF_STEP_HASH, acc ^ i);
    return acc;
}

static uint64_t bench_fiber_full_adr_b(KraftFiber *f, uint64_t iters) {
    volatile uint64_t local_sentinel = 0;
    f->observed_sp = (uintptr_t)&local_sentinel;
    uint64_t acc = 0x1337c0deULL;
    for (uint64_t i = 0; i < iters; i++) acc = kraft_perform_full_adr_b(f, EFF_STEP_HASH, acc ^ i);
    return acc;
}

static uint64_t bench_fiber_int_ret(KraftFiber *f, uint64_t iters) {
    uint64_t acc = 0x1337c0deULL;
    for (uint64_t i = 0; i < iters; i++) acc = kraft_perform_int_ret(f, EFF_STEP_HASH, acc ^ i);
    return acc;
}

static uint64_t bench_fiber_int_br(KraftFiber *f, uint64_t iters) {
    uint64_t acc = 0x1337c0deULL;
    for (uint64_t i = 0; i < iters; i++) acc = kraft_perform_int_br(f, EFF_STEP_HASH, acc ^ i);
    return acc;
}

static uint64_t bench_fiber_int_adr_b(KraftFiber *f, uint64_t iters) {
    uint64_t acc = 0x1337c0deULL;
    for (uint64_t i = 0; i < iters; i++) acc = kraft_perform_int_adr_b(f, EFF_STEP_HASH, acc ^ i);
    return acc;
}

/* ---------- Multi-Call-Site (4 distinct perform sites) Fiber ---------- */
static uint64_t bench_fiber_multisite4_adr_b(KraftFiber *f, uint64_t iters) {
    uint64_t acc = 0x1337c0deULL;
    uint64_t q = iters / 4;
    for (uint64_t i = 0; i < q; i++) {
        acc = kraft_perform_full_adr_b(f, EFF_STEP_HASH, acc ^ (i * 4 + 0));
        acc = kraft_perform_full_adr_b(f, EFF_STEP_HASH, acc ^ (i * 4 + 1));
        acc = kraft_perform_full_adr_b(f, EFF_STEP_HASH, acc ^ (i * 4 + 2));
        acc = kraft_perform_full_adr_b(f, EFF_STEP_HASH, acc ^ (i * 4 + 3));
    }
    return acc;
}

/* ---------- 8-Frame Outer-Return Deep-Stack RAS Benchmark ----------
 * Calls 8 non-tail, noinline frames deep, executes 1 perform+resume at depth 8,
 * then unwinds all 8 frames via real `ret` instructions!
 *   - `bl + br x16` leaks 2 RAS pushes per op -> misaligns ALL 8 outer `ret`s!
 *   - `adr x30; b + br x16` keeps RAS 100% balanced -> 0 outer-return RAS misses!
 */
#define DEFINE_DEEP8_CHAIN(SUFFIX, PERFORM_FN)                                          \
__attribute__((noinline)) static uint64_t deep8_leaf_##SUFFIX(KraftFiber *f, uint64_t x) { \
    __asm__ volatile("" : "+r"(x));                                                     \
    return PERFORM_FN(f, EFF_STEP_HASH, x) + 1ULL;                                      \
}                                                                                       \
__attribute__((noinline)) static uint64_t deep8_f7_##SUFFIX(KraftFiber *f, uint64_t x) { \
    uint64_t r = deep8_leaf_##SUFFIX(f, x ^ 7ULL);                                      \
    __asm__ volatile("" : "+r"(r)); return r + 7ULL;                                    \
}                                                                                       \
__attribute__((noinline)) static uint64_t deep8_f6_##SUFFIX(KraftFiber *f, uint64_t x) { \
    uint64_t r = deep8_f7_##SUFFIX(f, x ^ 6ULL);                                        \
    __asm__ volatile("" : "+r"(r)); return r + 6ULL;                                    \
}                                                                                       \
__attribute__((noinline)) static uint64_t deep8_f5_##SUFFIX(KraftFiber *f, uint64_t x) { \
    uint64_t r = deep8_f6_##SUFFIX(f, x ^ 5ULL);                                        \
    __asm__ volatile("" : "+r"(r)); return r + 5ULL;                                    \
}                                                                                       \
__attribute__((noinline)) static uint64_t deep8_f4_##SUFFIX(KraftFiber *f, uint64_t x) { \
    uint64_t r = deep8_f5_##SUFFIX(f, x ^ 4ULL);                                        \
    __asm__ volatile("" : "+r"(r)); return r + 4ULL;                                    \
}                                                                                       \
__attribute__((noinline)) static uint64_t deep8_f3_##SUFFIX(KraftFiber *f, uint64_t x) { \
    uint64_t r = deep8_f4_##SUFFIX(f, x ^ 3ULL);                                        \
    __asm__ volatile("" : "+r"(r)); return r + 3ULL;                                    \
}                                                                                       \
__attribute__((noinline)) static uint64_t deep8_f2_##SUFFIX(KraftFiber *f, uint64_t x) { \
    uint64_t r = deep8_f3_##SUFFIX(f, x ^ 2ULL);                                        \
    __asm__ volatile("" : "+r"(r)); return r + 2ULL;                                    \
}                                                                                       \
__attribute__((noinline)) static uint64_t deep8_f1_##SUFFIX(KraftFiber *f, uint64_t x) { \
    uint64_t r = deep8_f2_##SUFFIX(f, x ^ 1ULL);                                        \
    __asm__ volatile("" : "+r"(r)); return r + 1ULL;                                    \
}                                                                                       \
static uint64_t bench_fiber_deep8_##SUFFIX(KraftFiber *f, uint64_t iters) {             \
    uint64_t acc = 0x1337c0deULL;                                                       \
    for (uint64_t i = 0; i < iters; i++) {                                              \
        acc = deep8_f1_##SUFFIX(f, acc ^ i);                                            \
    }                                                                                   \
    return acc;                                                                         \
}

DEFINE_DEEP8_CHAIN(full_ret,   kraft_perform_full_ret)
DEFINE_DEEP8_CHAIN(full_br,    kraft_perform_full_br)
DEFINE_DEEP8_CHAIN(full_adr_b, kraft_perform_full_adr_b)

/* Direct-call 8-frame baseline (no effect switch, just 8 bl + 8 ret + direct call) */
__attribute__((noinline)) static uint64_t deep8_leaf_direct(uint64_t x) {
    __asm__ volatile("" : "+r"(x));
    return direct_handler_fn(x) + 1ULL;
}
__attribute__((noinline)) static uint64_t deep8_f7_direct(uint64_t x) { uint64_t r = deep8_leaf_direct(x ^ 7ULL); __asm__ volatile("" : "+r"(r)); return r + 7ULL; }
__attribute__((noinline)) static uint64_t deep8_f6_direct(uint64_t x) { uint64_t r = deep8_f7_direct(x ^ 6ULL);   __asm__ volatile("" : "+r"(r)); return r + 6ULL; }
__attribute__((noinline)) static uint64_t deep8_f5_direct(uint64_t x) { uint64_t r = deep8_f6_direct(x ^ 5ULL);   __asm__ volatile("" : "+r"(r)); return r + 5ULL; }
__attribute__((noinline)) static uint64_t deep8_f4_direct(uint64_t x) { uint64_t r = deep8_f5_direct(x ^ 4ULL);   __asm__ volatile("" : "+r"(r)); return r + 4ULL; }
__attribute__((noinline)) static uint64_t deep8_f3_direct(uint64_t x) { uint64_t r = deep8_f4_direct(x ^ 3ULL);   __asm__ volatile("" : "+r"(r)); return r + 3ULL; }
__attribute__((noinline)) static uint64_t deep8_f2_direct(uint64_t x) { uint64_t r = deep8_f3_direct(x ^ 2ULL);   __asm__ volatile("" : "+r"(r)); return r + 2ULL; }
__attribute__((noinline)) static uint64_t deep8_f1_direct(uint64_t x) { uint64_t r = deep8_f2_direct(x ^ 1ULL);   __asm__ volatile("" : "+r"(r)); return r + 1ULL; }

static uint64_t fp_verify_fiber_full_adr_b(KraftFiber *f, uint64_t iters) {
    double a0 = 1.125, a1 = 2.25, a2 = 3.5, a3 = 4.75;
    double a4 = 5.125, a5 = 6.25, a6 = 7.5, a7 = 8.75;
    uint64_t acc = 42;
    for (uint64_t i = 0; i < iters; i++) {
        __asm__ volatile("" : "+w"(a0), "+w"(a1), "+w"(a2), "+w"(a3),
                              "+w"(a4), "+w"(a5), "+w"(a6), "+w"(a7));
        acc = kraft_perform_full_adr_b(f, EFF_CHECK_FP, acc + i);
        a0 += 0.25; a1 += 0.5; a2 += 0.75; a3 += 1.0;
        a4 += 0.125; a5 += 0.375; a6 += 0.625; a7 += 0.875;
    }
    double sum = a0 + a1 + a2 + a3 + a4 + a5 + a6 + a7;
    return acc ^ (uint64_t)llround(sum * 8.0);
}

typedef struct NestedNode {
    KraftFiber child_fiber;
    uint64_t   iters;
} NestedNode;

static uint64_t nested_forward_full_adr_b(KraftFiber *self, uint64_t arg) {
    NestedNode *node = (NestedNode *)(uintptr_t)arg;
    uint64_t st = kraft_start(&node->child_fiber, node->iters);
    while (st == STATUS_PERFORM) {
        KraftCont k = { &node->child_fiber, node->child_fiber.cont_gen, 0 };
        uint64_t reply = kraft_perform_full_adr_b(self, node->child_fiber.eff_tag,
                                                  node->child_fiber.eff_payload);
        if (__builtin_expect(kraft_resume_full_adr_b(&k, reply, &st) != KRAFT_OK, 0)) abort();
    }
    return node->child_fiber.result;
}

static uint64_t single_op_fiber_full_adr_b(KraftFiber *f, uint64_t arg) {
    return kraft_perform_full_adr_b(f, EFF_STEP_HASH, arg);
}

/* ---------- Correctness & Safety Self-Tests ---------- */

static void run_safety_tests(void) {
    uint64_t iters = 10000;
    uint64_t expected = 0x1337c0deULL;
    for (uint64_t i = 0; i < iters; i++) expected = mix_step(expected ^ i);

    /* 1. Verify full_br + full_adr_b + 16 KiB stack bounds (10,000 checked ops) */
    KraftFiber f;
    if (kraft_fiber_alloc(&f, ABI_FULL_BR) != 0) { perror("kraft_fiber_alloc"); exit(1); }
    kraft_fiber_reset(&f, bench_fiber_full_br);
    uint64_t st = kraft_start(&f, iters);
    while (st == STATUS_PERFORM) {
        KraftCont k = { &f, f.cont_gen, 0 };
        if (kraft_resume_full_br(&k, mix_step(f.eff_payload), &st) != KRAFT_OK) exit(1);
    }
    if (f.result != expected || !(f.observed_sp >= f.stack_low && f.observed_sp < f.stack_high)) {
        fprintf(stderr, "FAIL: full_br checksum or stack range\n");
        exit(1);
    }

    kraft_fiber_reset(&f, bench_fiber_full_adr_b);
    st = kraft_start(&f, iters);
    while (st == STATUS_PERFORM) {
        KraftCont k = { &f, f.cont_gen, 0 };
        if (kraft_resume_full_adr_b(&k, mix_step(f.eff_payload), &st) != KRAFT_OK) exit(1);
    }
    if (f.result != expected || !(f.observed_sp >= f.stack_low && f.observed_sp < f.stack_high)) {
        fprintf(stderr, "FAIL: full_adr_b checksum or stack range\n");
        exit(1);
    }

    /* 2. Verify deep-8 outer-return chain matches direct-call reference exactly */
    uint64_t deep_iters = 2000;
    uint64_t deep_expected = 0x1337c0deULL;
    for (uint64_t i = 0; i < deep_iters; i++) deep_expected = deep8_f1_direct(deep_expected ^ i);
    kraft_fiber_reset(&f, bench_fiber_deep8_full_adr_b);
    st = kraft_start(&f, deep_iters);
    while (st == STATUS_PERFORM) {
        KraftCont k = { &f, f.cont_gen, 0 };
        if (kraft_resume_full_adr_b(&k, mix_step(f.eff_payload), &st) != KRAFT_OK) exit(1);
    }
    if (f.result != deep_expected) {
        fprintf(stderr, "FAIL: deep8_full_adr_b checksum mismatch\n");
        exit(1);
    }

    /* 3. Verify d8..d15 FP preservation under aggressive handler clobbering (1,000 ops) */
    uint64_t fp_iters = 1000;
    double ref_a[8] = {1.125, 2.25, 3.5, 4.75, 5.125, 6.25, 7.5, 8.75};
    double ref_d[8] = {0.25, 0.5, 0.75, 1.0, 0.125, 0.375, 0.625, 0.875};
    uint64_t fp_acc = 42;
    for (uint64_t i = 0; i < fp_iters; i++) {
        fp_acc = mix_step(fp_acc + i);
        for (int j = 0; j < 8; j++) ref_a[j] += ref_d[j];
    }
    double ref_sum = 0;
    for (int j = 0; j < 8; j++) ref_sum += ref_a[j];
    uint64_t fp_expected = fp_acc ^ (uint64_t)llround(ref_sum * 8.0);

    kraft_fiber_reset(&f, fp_verify_fiber_full_adr_b);
    st = kraft_start(&f, fp_iters);
    while (st == STATUS_PERFORM) {
        volatile double trash = (double)f.eff_payload * 3.14159265358979;
        __asm__ volatile(
            "fmov d8,  %d0\n fmov d9,  %d0\n fmov d10, %d0\n fmov d11, %d0\n"
            "fmov d12, %d0\n fmov d13, %d0\n fmov d14, %d0\n fmov d15, %d0\n"
            :: "w"(trash) : "d8","d9","d10","d11","d12","d13","d14","d15"
        );
        KraftCont k = { &f, f.cont_gen, 0 };
        if (kraft_resume_full_adr_b(&k, mix_step(f.eff_payload), &st) != KRAFT_OK) exit(1);
    }
    if (f.result != fp_expected) {
        fprintf(stderr, "FAIL: FP d8..d15 corruption!\n");
        exit(1);
    }

    /* 4. Verify CompCertFX affine one-shot linearity guard (double resume rejected) */
    kraft_fiber_reset(&f, single_op_fiber_full_adr_b);
    st = kraft_start(&f, 999);
    KraftCont k1 = { &f, f.cont_gen, 0 };
    KraftCont k_alias = k1;
    int rc1 = kraft_resume_full_adr_b(&k1, 1234, &st);
    int rc2 = kraft_resume_full_adr_b(&k_alias, 5678, &st);
    if (rc1 != KRAFT_OK || rc2 != KRAFT_ERR_DOUBLE_RESUME || f.result != 1234) {
        fprintf(stderr, "FAIL: 1-shot guard failed\n");
        exit(1);
    }

    kraft_fiber_free(&f);
    printf("SAFETY_TESTS: PASS (10,000-op checksum + deep8 checksum + 16KiB guarded stack + 1,000-op d8-d15 FP preservation + 1-shot KRAFT_ERR_DOUBLE_RESUME verified)\n");
}

static void print_row(const char *name, Stats s) {
    char pk_buf[16];
    if (isnan(s.peak_p50)) snprintf(pk_buf, sizeof(pk_buf), "     n/a");
    else                   snprintf(pk_buf, sizeof(pk_buf), "%8.2f", s.peak_p50);
    if (s.has_pmu) {
        printf("%-36s %s %7.2f %7.2f %7.1f %7.1f %6.2f %7.3f (%2d/%2d)\n",
               name, pk_buf, s.min, s.p50, s.cyc_p50, s.ins_p50, s.br_p50, s.bm_p50,
               s.peak_n, s.n_samples);
    } else {
        printf("%-36s %s %7.2f %7.2f     n/a     n/a    n/a     n/a (%2d/%2d)\n",
               name, pk_buf, s.min, s.p50, s.peak_n, s.n_samples);
    }
}

#define RUN_BENCH_PMU(OUT_STATS, N_SAMPLES, N_OPS, ...) do {                 \
    double _ns[64], _cyc[64], _ins[64], _br[64], _bm[64], _pk[64];           \
    int _pkn = 0;                                                            \
    long _thresh = (max_khz > 0) ? (max_khz * 98 / 100) : 0;                 \
    for (int _s = 0; _s < (N_SAMPLES); _s++) {                               \
        long _k0 = read_khz_fd(khz_fd);                                      \
        pmu_start(&pmu);                                                     \
        uint64_t _t0 = now_ns();                                             \
        __VA_ARGS__;                                                         \
        uint64_t _dt = now_ns() - _t0;                                       \
        PmuCounts _pc = pmu_stop(&pmu);                                      \
        long _k1 = read_khz_fd(khz_fd);                                      \
        double _per = (double)_dt / (double)(N_OPS);                         \
        _ns[_s]  = _per;                                                     \
        _cyc[_s] = (double)_pc.cyc   / (double)(N_OPS);                      \
        _ins[_s] = (double)_pc.ins   / (double)(N_OPS);                      \
        _br[_s]  = (double)_pc.br    / (double)(N_OPS);                      \
        _bm[_s]  = (double)_pc.bmiss / (double)(N_OPS);                      \
        if (_thresh > 0 && _k0 >= _thresh && _k1 >= _thresh) {               \
            _pk[_pkn++] = _per;                                              \
        }                                                                    \
    }                                                                        \
    OUT_STATS = compute_stats_pmu(_ns, _cyc, _ins, _br, _bm, _pk,            \
                                  (N_SAMPLES), _pkn, pmu.ok);                \
} while (0)

static void run_core_suite(int cpu, const char *core_label) {
    int actual_cpu = pin_to_cpu(cpu);
    long max_khz = read_cpu_max_khz(cpu);
    int khz_fd = open_cpu_khz_fd(cpu);
    PmuSet pmu = pmu_open_for_cpu(cpu);
    if (!pmu.ok) {
        fprintf(stderr, "WARN: perf_event_open unavailable on CPU %d (errno=%d)\n", cpu, errno);
    }

    KraftFiber f_int_br, f_int_adr, f_full_br, f_full_adr, f_int_ret, f_full_ret;
    KraftFiber f_ms4, f_deep_ret, f_deep_br, f_deep_adr, f_life, root_fiber;
    NestedNode n1, n2, n3;
    memset(&n1, 0, sizeof(n1));
    memset(&n2, 0, sizeof(n2));
    memset(&n3, 0, sizeof(n3));

    kraft_fiber_alloc(&f_int_br,   ABI_INT_BR);
    kraft_fiber_alloc(&f_int_adr,  ABI_INT_BR);
    kraft_fiber_alloc(&f_full_br,  ABI_FULL_BR);
    kraft_fiber_alloc(&f_full_adr, ABI_FULL_BR);
    kraft_fiber_alloc(&f_int_ret,  ABI_INT_RET);
    kraft_fiber_alloc(&f_full_ret, ABI_FULL_RET);
    kraft_fiber_alloc(&f_ms4,      ABI_FULL_BR);
    kraft_fiber_alloc(&f_deep_ret, ABI_FULL_RET);
    kraft_fiber_alloc(&f_deep_br,  ABI_FULL_BR);
    kraft_fiber_alloc(&f_deep_adr, ABI_FULL_BR);
    kraft_fiber_alloc(&f_life,     ABI_FULL_BR);
    kraft_fiber_alloc(&root_fiber, ABI_FULL_BR);
    kraft_fiber_alloc(&n1.child_fiber, ABI_FULL_BR);
    kraft_fiber_alloc(&n2.child_fiber, ABI_FULL_BR);
    kraft_fiber_alloc(&n3.child_fiber, ABI_FULL_BR);

    /* Pre-fault every 16 KiB fiber stack page */
    kraft_fiber_reset(&f_int_br,   bench_fiber_int_br);          (void)kraft_start(&f_int_br, 1);
    kraft_fiber_reset(&f_int_adr,  bench_fiber_int_adr_b);       (void)kraft_start(&f_int_adr, 1);
    kraft_fiber_reset(&f_full_br,  bench_fiber_full_br);         (void)kraft_start(&f_full_br, 1);
    kraft_fiber_reset(&f_full_adr, bench_fiber_full_adr_b);      (void)kraft_start(&f_full_adr, 1);
    kraft_fiber_reset(&f_int_ret,  bench_fiber_int_ret);         (void)kraft_start(&f_int_ret, 1);
    kraft_fiber_reset(&f_full_ret, bench_fiber_full_ret);        (void)kraft_start(&f_full_ret, 1);
    kraft_fiber_reset(&f_ms4,      bench_fiber_multisite4_adr_b);(void)kraft_start(&f_ms4, 4);
    kraft_fiber_reset(&f_deep_ret, bench_fiber_deep8_full_ret);  (void)kraft_start(&f_deep_ret, 1);
    kraft_fiber_reset(&f_deep_br,  bench_fiber_deep8_full_br);   (void)kraft_start(&f_deep_br, 1);
    kraft_fiber_reset(&f_deep_adr, bench_fiber_deep8_full_adr_b);(void)kraft_start(&f_deep_adr, 1);

    int pfd[2];
    if (pipe(pfd) != 0) { perror("pipe"); exit(1); }

    long ramped_khz = ramp_cpu_dvfs(cpu, 200, 400);

    const int SAMPLES = 25;
    const uint64_t N_FAST = 400000;
    volatile uint64_t sink = 0;

    Stats st_direct, st_indirect, st_int_br, st_int_adr, st_full_br, st_full_adr;
    Stats st_int_ret, st_full_ret, st_ms4, st_deep_dir, st_deep_ret, st_deep_br, st_deep_adr;
    Stats st_nested4, st_life, st_pipe1, st_pipe2;

    RUN_BENCH_PMU(st_direct, SAMPLES, N_FAST, {
        uint64_t acc = 0x1337c0deULL;
        for (uint64_t i = 0; i < N_FAST; i++) acc = direct_handler_fn(acc ^ i);
        sink ^= acc;
    });

    RUN_BENCH_PMU(st_indirect, SAMPLES, N_FAST, {
        uint64_t acc = 0x1337c0deULL;
        for (uint64_t i = 0; i < N_FAST; i++) acc = indirect_handler_ptr(acc ^ i);
        sink ^= acc;
    });

    RUN_BENCH_PMU(st_int_br, SAMPLES, N_FAST, {
        kraft_fiber_reset(&f_int_br, bench_fiber_int_br);
        uint64_t st = kraft_start(&f_int_br, N_FAST);
        while (st == STATUS_PERFORM) {
            KraftCont k = { &f_int_br, f_int_br.cont_gen, 0 };
            if (__builtin_expect(kraft_resume_int_br(&k, mix_step(f_int_br.eff_payload), &st) != KRAFT_OK, 0)) abort();
        }
        sink ^= f_int_br.result;
    });

    RUN_BENCH_PMU(st_int_adr, SAMPLES, N_FAST, {
        kraft_fiber_reset(&f_int_adr, bench_fiber_int_adr_b);
        uint64_t st = kraft_start(&f_int_adr, N_FAST);
        while (st == STATUS_PERFORM) {
            KraftCont k = { &f_int_adr, f_int_adr.cont_gen, 0 };
            if (__builtin_expect(kraft_resume_int_adr_b(&k, mix_step(f_int_adr.eff_payload), &st) != KRAFT_OK, 0)) abort();
        }
        sink ^= f_int_adr.result;
    });

    RUN_BENCH_PMU(st_full_br, SAMPLES, N_FAST, {
        kraft_fiber_reset(&f_full_br, bench_fiber_full_br);
        uint64_t st = kraft_start(&f_full_br, N_FAST);
        while (st == STATUS_PERFORM) {
            KraftCont k = { &f_full_br, f_full_br.cont_gen, 0 };
            if (__builtin_expect(kraft_resume_full_br(&k, mix_step(f_full_br.eff_payload), &st) != KRAFT_OK, 0)) abort();
        }
        sink ^= f_full_br.result;
    });

    RUN_BENCH_PMU(st_full_adr, SAMPLES, N_FAST, {
        kraft_fiber_reset(&f_full_adr, bench_fiber_full_adr_b);
        uint64_t st = kraft_start(&f_full_adr, N_FAST);
        while (st == STATUS_PERFORM) {
            KraftCont k = { &f_full_adr, f_full_adr.cont_gen, 0 };
            if (__builtin_expect(kraft_resume_full_adr_b(&k, mix_step(f_full_adr.eff_payload), &st) != KRAFT_OK, 0)) abort();
        }
        sink ^= f_full_adr.result;
    });

    RUN_BENCH_PMU(st_int_ret, SAMPLES, N_FAST, {
        kraft_fiber_reset(&f_int_ret, bench_fiber_int_ret);
        uint64_t st = kraft_start(&f_int_ret, N_FAST);
        while (st == STATUS_PERFORM) {
            KraftCont k = { &f_int_ret, f_int_ret.cont_gen, 0 };
            if (__builtin_expect(kraft_resume_int_ret(&k, mix_step(f_int_ret.eff_payload), &st) != KRAFT_OK, 0)) abort();
        }
        sink ^= f_int_ret.result;
    });

    RUN_BENCH_PMU(st_full_ret, SAMPLES, N_FAST, {
        kraft_fiber_reset(&f_full_ret, bench_fiber_full_ret);
        uint64_t st = kraft_start(&f_full_ret, N_FAST);
        while (st == STATUS_PERFORM) {
            KraftCont k = { &f_full_ret, f_full_ret.cont_gen, 0 };
            if (__builtin_expect(kraft_resume_full_ret(&k, mix_step(f_full_ret.eff_payload), &st) != KRAFT_OK, 0)) abort();
        }
        sink ^= f_full_ret.result;
    });

    RUN_BENCH_PMU(st_ms4, SAMPLES, N_FAST, {
        kraft_fiber_reset(&f_ms4, bench_fiber_multisite4_adr_b);
        uint64_t st = kraft_start(&f_ms4, N_FAST);
        while (st == STATUS_PERFORM) {
            KraftCont k = { &f_ms4, f_ms4.cont_gen, 0 };
            if (__builtin_expect(kraft_resume_full_adr_b(&k, mix_step(f_ms4.eff_payload), &st) != KRAFT_OK, 0)) abort();
        }
        sink ^= f_ms4.result;
    });

    /* Outer-return 8-frame deep-stack RAS balance suite */
    const uint64_t N_DEEP = 100000;
    RUN_BENCH_PMU(st_deep_dir, SAMPLES, N_DEEP, {
        uint64_t acc = 0x1337c0deULL;
        for (uint64_t i = 0; i < N_DEEP; i++) acc = deep8_f1_direct(acc ^ i);
        sink ^= acc;
    });

    RUN_BENCH_PMU(st_deep_ret, SAMPLES, N_DEEP, {
        kraft_fiber_reset(&f_deep_ret, bench_fiber_deep8_full_ret);
        uint64_t st = kraft_start(&f_deep_ret, N_DEEP);
        while (st == STATUS_PERFORM) {
            KraftCont k = { &f_deep_ret, f_deep_ret.cont_gen, 0 };
            if (__builtin_expect(kraft_resume_full_ret(&k, mix_step(f_deep_ret.eff_payload), &st) != KRAFT_OK, 0)) abort();
        }
        sink ^= f_deep_ret.result;
    });

    RUN_BENCH_PMU(st_deep_br, SAMPLES, N_DEEP, {
        kraft_fiber_reset(&f_deep_br, bench_fiber_deep8_full_br);
        uint64_t st = kraft_start(&f_deep_br, N_DEEP);
        while (st == STATUS_PERFORM) {
            KraftCont k = { &f_deep_br, f_deep_br.cont_gen, 0 };
            if (__builtin_expect(kraft_resume_full_br(&k, mix_step(f_deep_br.eff_payload), &st) != KRAFT_OK, 0)) abort();
        }
        sink ^= f_deep_br.result;
    });

    RUN_BENCH_PMU(st_deep_adr, SAMPLES, N_DEEP, {
        kraft_fiber_reset(&f_deep_adr, bench_fiber_deep8_full_adr_b);
        uint64_t st = kraft_start(&f_deep_adr, N_DEEP);
        while (st == STATUS_PERFORM) {
            KraftCont k = { &f_deep_adr, f_deep_adr.cont_gen, 0 };
            if (__builtin_expect(kraft_resume_full_adr_b(&k, mix_step(f_deep_adr.eff_payload), &st) != KRAFT_OK, 0)) abort();
        }
        sink ^= f_deep_adr.result;
    });

    const uint64_t N_NEST = 100000;
    RUN_BENCH_PMU(st_nested4, SAMPLES, N_NEST, {
        n3.iters = N_NEST;
        n2.iters = (uint64_t)(uintptr_t)&n3;
        n1.iters = (uint64_t)(uintptr_t)&n2;
        kraft_fiber_reset(&n3.child_fiber, bench_fiber_full_adr_b);
        kraft_fiber_reset(&n2.child_fiber, nested_forward_full_adr_b);
        kraft_fiber_reset(&n1.child_fiber, nested_forward_full_adr_b);
        kraft_fiber_reset(&root_fiber, nested_forward_full_adr_b);
        uint64_t st = kraft_start(&root_fiber, (uint64_t)(uintptr_t)&n1);
        while (st == STATUS_PERFORM) {
            KraftCont k = { &root_fiber, root_fiber.cont_gen, 0 };
            if (__builtin_expect(kraft_resume_full_adr_b(&k, mix_step(root_fiber.eff_payload), &st) != KRAFT_OK, 0)) abort();
        }
        sink ^= root_fiber.result;
    });

    const uint64_t N_LIFE = 100000;
    RUN_BENCH_PMU(st_life, SAMPLES, N_LIFE, {
        uint64_t acc = 0;
        for (uint64_t i = 0; i < N_LIFE; i++) {
            kraft_fiber_reset(&f_life, single_op_fiber_full_adr_b);
            uint64_t st = kraft_start(&f_life, i);
            KraftCont k = { &f_life, f_life.cont_gen, 0 };
            if (__builtin_expect(kraft_resume_full_adr_b(&k, mix_step(f_life.eff_payload), &st) != KRAFT_OK, 0)) abort();
            acc ^= f_life.result;
        }
        sink ^= acc;
    });

    const uint64_t N_PIPE = 25000;
    RUN_BENCH_PMU(st_pipe1, SAMPLES, N_PIPE, {
        uint8_t b = 0x5a;
        for (uint64_t i = 0; i < N_PIPE; i++) {
            if (write(pfd[1], &b, 1) != 1) abort();
            if (read(pfd[0], &b, 1) != 1) abort();
        }
        sink ^= b;
    });
    close(pfd[0]);
    close(pfd[1]);

    kraft_fiber_free(&f_int_br);
    kraft_fiber_free(&f_int_adr);
    kraft_fiber_free(&f_full_br);
    kraft_fiber_free(&f_full_adr);
    kraft_fiber_free(&f_int_ret);
    kraft_fiber_free(&f_full_ret);
    kraft_fiber_free(&f_ms4);
    kraft_fiber_free(&f_deep_ret);
    kraft_fiber_free(&f_deep_br);
    kraft_fiber_free(&f_deep_adr);
    kraft_fiber_free(&f_life);
    kraft_fiber_free(&n3.child_fiber);
    kraft_fiber_free(&n2.child_fiber);
    kraft_fiber_free(&n1.child_fiber);
    kraft_fiber_free(&root_fiber);

    /* Cross-process POSIX pipe ping-pong (reference OS boundary; NOT replaced by KRAFT) */
    const int SAMPLES_IPC = 10;
    const uint64_t N_IPC = 5000;
    int c2p[2], p2c[2];
    if (pipe(c2p) != 0 || pipe(p2c) != 0) { perror("pipe"); exit(1); }
    pid_t pid = fork();
    if (pid < 0) { perror("fork"); exit(1); }
    if (pid == 0) {
        pin_to_cpu(cpu);
        close(p2c[1]);
        close(c2p[0]);
        uint8_t b = 0;
        while (read(p2c[0], &b, 1) == 1) {
            b ^= 1;
            if (write(c2p[1], &b, 1) != 1) _exit(1);
        }
        close(p2c[0]);
        close(c2p[1]);
        _exit(0);
    }
    close(p2c[0]);
    close(c2p[1]);
    RUN_BENCH_PMU(st_pipe2, SAMPLES_IPC, N_IPC, {
        uint8_t b = 0x42;
        for (uint64_t i = 0; i < N_IPC; i++) {
            if (write(p2c[1], &b, 1) != 1) abort();
            if (read(c2p[0], &b, 1) != 1) abort();
        }
        sink ^= b;
    });
    close(p2c[1]);
    close(c2p[0]);
    int wstatus = 0;
    waitpid(pid, &wstatus, 0);
    pmu_close(&pmu);
    if (khz_fd >= 0) close(khz_fd);

    printf("\n=== CORE SUITE (HW PMU exclude_kernel=1): %s (CPU %d, pmu_type=%ld, ramped=%ld MHz, max=%ld MHz) ===\n",
           core_label, actual_cpu, pmu.pmu_type, ramped_khz / 1000, max_khz / 1000);
    printf("%-36s %8s %7s %7s %7s %7s %6s %7s %s\n",
           "Benchmark", "peak(ns)", "min(ns)", "p50(ns)", "cyc/op", "ins/op", "br/op", "bmiss", "peak-n");
    print_row("direct_fn_call (noinline)",          st_direct);
    print_row("indirect_fn_ptr_call",               st_indirect);
    print_row("loop_1site (int, bl+br x16)",        st_int_br);
    print_row("loop_1site (int, adr+b+br x16)",     st_int_adr);
    print_row("loop_1site (full, bl+br x16)",       st_full_br);
    print_row("loop_1site (full, adr+b+br x16)",    st_full_adr);
    print_row("loop_1site (int, bl+ret/RAS)",       st_int_ret);
    print_row("loop_1site (full, bl+ret/RAS)",      st_full_ret);
    print_row("loop_4sites (full, adr+b+br x16)",   st_ms4);
    print_row("deep8_outer_ret (direct baseline)",  st_deep_dir);
    print_row("deep8_outer_ret (full, bl+ret)",     st_deep_ret);
    print_row("deep8_outer_ret (full, bl+br LEAK)", st_deep_br);
    print_row("deep8_outer_ret (full, adr+b BAL)",  st_deep_adr);
    print_row("nested_4_handlers (full, adr+b)",    st_nested4);
    print_row("fiber_reset+1op+finish (adr+b)",     st_life);
    print_row("unix_pipe_write_read (1-thread)",    st_pipe1);
    print_row("unix_pipe_pingpong (2-proc ref)",    st_pipe2);
    printf("  (Note: PMU cyc/ins/br/bmiss use exclude_kernel=1; unix_pipe_* cyc/op shows userspace wrapper only, while ns includes kernel.)\n");

    printf("PMU_SUMMARY (%s): loop_full_adr=%.1f cyc (%.3f bmiss) vs loop_full_ret=%.1f cyc (%.3f bmiss) [%.2fx cyc] | deep8_bl_br=%.1f cyc (%.3f bmiss) vs deep8_adr_b=%.1f cyc (%.3f bmiss) [%.2fx cyc] | deep8_ret=%.1f cyc (%.3f bmiss)\n",
           core_label,
           st_full_adr.cyc_p50, st_full_adr.bm_p50,
           st_full_ret.cyc_p50, st_full_ret.bm_p50,
           st_full_ret.cyc_p50 / (st_full_adr.cyc_p50 > 0 ? st_full_adr.cyc_p50 : 1.0),
           st_deep_br.cyc_p50,  st_deep_br.bm_p50,
           st_deep_adr.cyc_p50, st_deep_adr.bm_p50,
           st_deep_br.cyc_p50  / (st_deep_adr.cyc_p50 > 0 ? st_deep_adr.cyc_p50 : 1.0),
           st_deep_ret.cyc_p50, st_deep_ret.bm_p50);
    (void)sink;
}

static int run_single_variant(const char *variant, int cpu, uint64_t iters) {
    pin_to_cpu(cpu);
    KraftFiber f;
    volatile uint64_t sink = 0;

    if (strcmp(variant, "full_ret") == 0) {
        kraft_fiber_alloc(&f, ABI_FULL_RET);
        kraft_fiber_reset(&f, bench_fiber_full_ret);
        uint64_t st = kraft_start(&f, iters);
        while (st == STATUS_PERFORM) {
            KraftCont k = { &f, f.cont_gen, 0 };
            if (kraft_resume_full_ret(&k, mix_step(f.eff_payload), &st) != KRAFT_OK) abort();
        }
        sink = f.result;
        kraft_fiber_free(&f);
    } else if (strcmp(variant, "full_br") == 0) {
        kraft_fiber_alloc(&f, ABI_FULL_BR);
        kraft_fiber_reset(&f, bench_fiber_full_br);
        uint64_t st = kraft_start(&f, iters);
        while (st == STATUS_PERFORM) {
            KraftCont k = { &f, f.cont_gen, 0 };
            if (kraft_resume_full_br(&k, mix_step(f.eff_payload), &st) != KRAFT_OK) abort();
        }
        sink = f.result;
        kraft_fiber_free(&f);
    } else if (strcmp(variant, "full_adr_b") == 0) {
        kraft_fiber_alloc(&f, ABI_FULL_BR);
        kraft_fiber_reset(&f, bench_fiber_full_adr_b);
        uint64_t st = kraft_start(&f, iters);
        while (st == STATUS_PERFORM) {
            KraftCont k = { &f, f.cont_gen, 0 };
            if (kraft_resume_full_adr_b(&k, mix_step(f.eff_payload), &st) != KRAFT_OK) abort();
        }
        sink = f.result;
        kraft_fiber_free(&f);
    } else if (strcmp(variant, "deep8_ret") == 0) {
        kraft_fiber_alloc(&f, ABI_FULL_RET);
        kraft_fiber_reset(&f, bench_fiber_deep8_full_ret);
        uint64_t st = kraft_start(&f, iters);
        while (st == STATUS_PERFORM) {
            KraftCont k = { &f, f.cont_gen, 0 };
            if (kraft_resume_full_ret(&k, mix_step(f.eff_payload), &st) != KRAFT_OK) abort();
        }
        sink = f.result;
        kraft_fiber_free(&f);
    } else if (strcmp(variant, "deep8_bl_br") == 0) {
        kraft_fiber_alloc(&f, ABI_FULL_BR);
        kraft_fiber_reset(&f, bench_fiber_deep8_full_br);
        uint64_t st = kraft_start(&f, iters);
        while (st == STATUS_PERFORM) {
            KraftCont k = { &f, f.cont_gen, 0 };
            if (kraft_resume_full_br(&k, mix_step(f.eff_payload), &st) != KRAFT_OK) abort();
        }
        sink = f.result;
        kraft_fiber_free(&f);
    } else if (strcmp(variant, "deep8_adr_b") == 0) {
        kraft_fiber_alloc(&f, ABI_FULL_BR);
        kraft_fiber_reset(&f, bench_fiber_deep8_full_adr_b);
        uint64_t st = kraft_start(&f, iters);
        while (st == STATUS_PERFORM) {
            KraftCont k = { &f, f.cont_gen, 0 };
            if (kraft_resume_full_adr_b(&k, mix_step(f.eff_payload), &st) != KRAFT_OK) abort();
        }
        sink = f.result;
        kraft_fiber_free(&f);
    } else {
        fprintf(stderr, "Unknown variant: %s (expected full_ret|full_br|full_adr_b|deep8_ret|deep8_bl_br|deep8_adr_b)\n", variant);
        return 2;
    }
    printf("VARIANT_DONE variant=%s cpu=%d iters=%llu sink=0x%llx\n",
           variant, cpu, (unsigned long long)iters, (unsigned long long)sink);
    return 0;
}

int main(int argc, char **argv) {
    if (argc >= 3 && strcmp(argv[1], "--run") == 0) {
        int cpu = (argc >= 4) ? atoi(argv[3]) : 4;
        uint64_t iters = (argc >= 5) ? strtoull(argv[4], NULL, 10) : 2000000ULL;
        return run_single_variant(argv[2], cpu, iters);
    }

    uint64_t ctr = read_ctr_el0();
    uint64_t dminline = 4ULL << ((ctr >> 16) & 0xf);
    uint64_t iminline = 4ULL << (ctr & 0xf);
    uint64_t cntfrq   = read_cntfrq();
    long pagesize     = sysconf(_SC_PAGESIZE);

    printf("KRAFT Prototype A — Native AArch64 One-Shot Algebraic Effect Stack-Switch Benchmark (HW PMU)\n");
    printf("HW_INFO: pagesize=%ld B | CTR_EL0 DminLine=%llu B IminLine=%llu B | CNTFRQ_EL0=%llu Hz | sizeof(KraftCtx)=%zu B\n",
           pagesize,
           (unsigned long long)dminline,
           (unsigned long long)iminline,
           (unsigned long long)cntfrq,
           sizeof(KraftCtx));

    run_safety_tests();
    run_core_suite(4, "Firestorm P-core");
    run_core_suite(0, "Icestorm E-core");
    return 0;
}
