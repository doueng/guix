#define _GNU_SOURCE
#include <asm/kvm.h>
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <linux/kvm.h>
#include <linux/perf_event.h>
#include <math.h>
#include <sched.h>
#include <signal.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

/*
 * KÖL (Keel) Hardest-Unknown Stress Test #2:
 * Real Apple M1 /dev/kvm AArch64 Micro-Hypervisor, Dirty-Log Restore,
 * Guest-Only Hardware PMU Determinism (exclude_host=1), & Guest-Only PMI Skid
 *
 * Probes & Benchmarks:
 *  1. KVM capabilities on Apple M1 Linux 7.3.7-asahi (36-bit IPA, dirty log ring,
 *     manual dirty log protect2, ARM PMUv3, PTRAUTH, PSCI 0.2, 16 KB host pages).
 *  2. KVM_ARM_VCPU_PMU_V3 probe (using dynamic Apple PMU type from sysfs; probes
 *     no-vGIC, uninitialized-vGIC, and initialized-vGICv3 attribute sequences).
 *  3. VM + vCPU creation latency (20 iterations, with working vcpu_fd VCPU_INIT check).
 *  4. MMIO VM-exit round-trip latency (10,000 exits) & in-kernel HVC SMCCC_VERSION latency.
 *  5. Full vCPU register inventory (KVM_GET_REG_LIST) + save/restore cost.
 *  6. Eager-Copy Snapshot + Selective 16 KB Dirty-Page Restore latency across D = 1, 10,
 *     100, 1000 dirty pages (reports eager memcpy snapshot time + true end-to-end medians
 *     for BOTH Core-36 AND Full-257 register restores; NOT CoW fork!).
 *  7. Deterministic Replay & Cross-Timeline Isolation Check (pure-function guest with
 *     CNTVCT_EL0 masked in deterministic hash and separately shown drifting in raw RAM).
 *  8. Guest-Only Hardware PMU Determinism under KVM (exclude_host=1, EL1 VBAR_EL1
 *     exception vectors, 2x svc #0 / eret round-trips per iter, unmasked EL1 IRQs via
 *     daifclr #2) for RAW_0x8d_BRANCH and RAW_0x8c_INST_ALL on P-core (N=50,000) & E-core.
 *  9. Guest-Only PMI Overflow Skid under KVM (exclude_host=1, sample_period=20000,
 *     SIGRTMIN EINTR + perf mmap ring PERF_SAMPLE_READ) on P-core and E-core.
 */

#define GUEST_RAM_GPA   0x40000000ULL
#define GUEST_RAM_SIZE  (16ULL * 1024ULL * 1024ULL) /* 16 MiB = 1024 x 16 KB pages */
#define PAGE_SIZE_16K   16384ULL
#define NUM_GUEST_PAGES (GUEST_RAM_SIZE / PAGE_SIZE_16K)

#define CTRL_OFF        0x3000ULL
#define MMIO_PING       0x10000000ULL
#define MMIO_CTRL       0x10000008ULL
#define MMIO_DEV_IN     0x10000010ULL

#define PSTATE_EL1H_DAIF 0x3c5ULL

#define CORE_REG_ID(field) \
    (KVM_REG_ARM64 | KVM_REG_SIZE_U64 | KVM_REG_ARM_CORE | KVM_REG_ARM_CORE_REG(field))

struct guest_ctrl {
    uint64_t mode;
    uint64_t param_count;
    uint64_t compute_iters;
    uint64_t seed;
    uint64_t out_hash;
    uint64_t out_cntvct_0;
    uint64_t out_cntvct_1;
    uint64_t out_mmio_in;
    uint64_t out_hvc_ret;
    uint64_t out_svc_count;
    uint64_t out_irq_count;
    uint64_t out_pmu_val;
    uint64_t out_pmceid0;
    uint64_t out_pmceid1;
    uint64_t out_pmcr;
};

struct perf_read_fmt {
    uint64_t value;
    uint64_t time_enabled;
    uint64_t time_running;
};

static volatile sig_atomic_t g_pmi_sig_count = 0;

static void pmi_sig_handler(int sig, siginfo_t *si, void *uctx) {
    (void)sig;
    (void)si;
    (void)uctx;
    g_pmi_sig_count++;
}

static long perf_event_open_sys(struct perf_event_attr *hw_event, pid_t pid,
                                int cpu, int group_fd, unsigned long flags) {
    return syscall(__NR_perf_event_open, hw_event, pid, cpu, group_fd, flags);
}

static int read_pmu_type(const char *name) {
    char path[256];
    snprintf(path, sizeof(path), "/sys/bus/event_source/devices/%s/type", name);
    FILE *f = fopen(path, "r");
    if (!f) return -1;
    int t = -1;
    if (fscanf(f, "%d", &t) != 1) t = -1;
    fclose(f);
    return t;
}

static uint64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static uint64_t read_host_cntfrq(void) {
    uint64_t v;
    __asm__ volatile("mrs %0, cntfrq_el0" : "=r"(v));
    return v;
}

static int pin_to_cpu(int cpu) {
    cpu_set_t set;
    CPU_ZERO(&set);
    CPU_SET(cpu, &set);
    if (sched_setaffinity(0, sizeof(set), &set) != 0) return -1;
    sched_yield();
    return (sched_getcpu() == cpu) ? 0 : -1;
}

static uint64_t fnv1a_64(const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    uint64_t h = 14695981039346656037ULL;
    for (size_t i = 0; i < len; i++) {
        h ^= (uint64_t)p[i];
        h *= 1099511628211ULL;
    }
    return h;
}

static uint64_t hash_ram_no_cntvct(const uint8_t *ram, size_t len) {
    uint64_t h = 14695981039346656037ULL;
    size_t skip_lo = CTRL_OFF + 0x28;
    size_t skip_hi = CTRL_OFF + 0x38;
    for (size_t i = 0; i < len; i++) {
        uint8_t b = (i >= skip_lo && i < skip_hi) ? 0 : ram[i];
        h ^= (uint64_t)b;
        h *= 1099511628211ULL;
    }
    return h;
}

static int cmp_u64(const void *a, const void *b) {
    uint64_t x = *(const uint64_t *)a;
    uint64_t y = *(const uint64_t *)b;
    return (x > y) - (x < y);
}

static int cmp_i64(const void *a, const void *b) {
    int64_t x = *(const int64_t *)a;
    int64_t y = *(const int64_t *)b;
    return (x > y) - (x < y);
}

static int set_reg64(int vcpu_fd, uint64_t id, uint64_t val) {
    struct kvm_one_reg reg = { .id = id, .addr = (uint64_t)(uintptr_t)&val };
    return ioctl(vcpu_fd, KVM_SET_ONE_REG, &reg);
}

static int get_reg64(int vcpu_fd, uint64_t id, uint64_t *val) {
    struct kvm_one_reg reg = { .id = id, .addr = (uint64_t)(uintptr_t)val };
    return ioctl(vcpu_fd, KVM_GET_ONE_REG, &reg);
}

struct reg_entry {
    uint64_t id;
    size_t size;
    uint8_t val[32];
    bool writable;
};

struct vcpu_snapshot {
    struct reg_entry *regs;
    size_t total_listed;
    size_t readable;
    size_t restorable;
};

static size_t reg_id_size(uint64_t id) {
    uint64_t sz_code = (id & KVM_REG_SIZE_MASK) >> KVM_REG_SIZE_SHIFT;
    if (sz_code > 8) return 0;
    return 1ULL << sz_code;
}

static int vcpu_snapshot_init(int vcpu_fd, struct vcpu_snapshot *snap) {
    memset(snap, 0, sizeof(*snap));
    struct kvm_reg_list probe = { .n = 0 };
    if (ioctl(vcpu_fd, KVM_GET_REG_LIST, &probe) < 0 && errno != E2BIG) {
        return -1;
    }
    size_t n = probe.n;
    struct kvm_reg_list *list = calloc(1, sizeof(*list) + n * sizeof(uint64_t));
    if (!list) return -1;
    list->n = n;
    if (ioctl(vcpu_fd, KVM_GET_REG_LIST, list) < 0) {
        free(list);
        return -1;
    }
    snap->total_listed = list->n;
    snap->regs = calloc(list->n, sizeof(struct reg_entry));
    if (!snap->regs) {
        free(list);
        return -1;
    }
    size_t kept = 0;
    for (size_t i = 0; i < list->n; i++) {
        uint64_t id = list->reg[i];
        size_t sz = reg_id_size(id);
        if (sz == 0 || sz > sizeof(snap->regs[0].val)) continue;
        struct kvm_one_reg r = { .id = id, .addr = (uint64_t)(uintptr_t)snap->regs[kept].val };
        if (ioctl(vcpu_fd, KVM_GET_ONE_REG, &r) == 0) {
            snap->regs[kept].id = id;
            snap->regs[kept].size = sz;
            if (ioctl(vcpu_fd, KVM_SET_ONE_REG, &r) == 0) {
                snap->regs[kept].writable = true;
                snap->restorable++;
            } else {
                snap->regs[kept].writable = false;
            }
            kept++;
        }
    }
    snap->readable = kept;
    free(list);
    return 0;
}

static int vcpu_snapshot_save(int vcpu_fd, struct vcpu_snapshot *snap) {
    for (size_t i = 0; i < snap->readable; i++) {
        if (!snap->regs[i].writable) continue;
        struct kvm_one_reg r = {
            .id = snap->regs[i].id,
            .addr = (uint64_t)(uintptr_t)snap->regs[i].val
        };
        if (ioctl(vcpu_fd, KVM_GET_ONE_REG, &r) < 0) return -1;
    }
    return 0;
}

static int vcpu_snapshot_restore(int vcpu_fd, const struct vcpu_snapshot *snap) {
    for (size_t i = 0; i < snap->readable; i++) {
        if (!snap->regs[i].writable) continue;
        struct kvm_one_reg r = {
            .id = snap->regs[i].id,
            .addr = (uint64_t)(uintptr_t)snap->regs[i].val
        };
        if (ioctl(vcpu_fd, KVM_SET_ONE_REG, &r) < 0) return -1;
    }
    return 0;
}

struct core_snapshot {
    uint64_t regs[31];
    uint64_t sp;
    uint64_t pc;
    uint64_t pstate;
    uint64_t sp_el1;
    uint64_t cntvct;
    bool has_cntvct;
};

static int core_snapshot_save(int vcpu_fd, struct core_snapshot *cs) {
    for (int i = 0; i < 31; i++) {
        if (get_reg64(vcpu_fd, CORE_REG_ID(regs.regs[i]), &cs->regs[i]) < 0) return -1;
    }
    if (get_reg64(vcpu_fd, CORE_REG_ID(regs.sp), &cs->sp) < 0) return -1;
    if (get_reg64(vcpu_fd, CORE_REG_ID(regs.pc), &cs->pc) < 0) return -1;
    if (get_reg64(vcpu_fd, CORE_REG_ID(regs.pstate), &cs->pstate) < 0) return -1;
    if (get_reg64(vcpu_fd, CORE_REG_ID(sp_el1), &cs->sp_el1) < 0) return -1;
    cs->has_cntvct = (get_reg64(vcpu_fd, KVM_REG_ARM_TIMER_CNT, &cs->cntvct) == 0);
    return 0;
}

static int core_snapshot_restore(int vcpu_fd, const struct core_snapshot *cs, bool restore_cntvct) {
    for (int i = 0; i < 31; i++) {
        if (set_reg64(vcpu_fd, CORE_REG_ID(regs.regs[i]), cs->regs[i]) < 0) return -1;
    }
    if (set_reg64(vcpu_fd, CORE_REG_ID(regs.sp), cs->sp) < 0) return -1;
    if (set_reg64(vcpu_fd, CORE_REG_ID(regs.pc), cs->pc) < 0) return -1;
    if (set_reg64(vcpu_fd, CORE_REG_ID(regs.pstate), cs->pstate) < 0) return -1;
    if (set_reg64(vcpu_fd, CORE_REG_ID(sp_el1), cs->sp_el1) < 0) return -1;
    if (restore_cntvct && cs->has_cntvct) {
        (void)set_reg64(vcpu_fd, KVM_REG_ARM_TIMER_CNT, cs->cntvct);
    }
    return 0;
}

static uint64_t hash_core_regs(const struct core_snapshot *cs) {
    return fnv1a_64(cs, offsetof(struct core_snapshot, cntvct));
}

static void probe_pmu_v3(int kvm_fd, unsigned long vm_type, int firestorm_pmu_type) {
    printf("--- [2] KVM_ARM_VCPU_PMU_V3 Hardware Probe (vm_type=IPA %lu-bit, firestorm_pmu=%d) ---\n",
           vm_type, firestorm_pmu_type);
    int cap = ioctl(kvm_fd, KVM_CHECK_EXTENSION, KVM_CAP_ARM_PMU_V3);
    printf("  KVM_CHECK_EXTENSION(KVM_CAP_ARM_PMU_V3) = %d (errno=%d: %s)\n",
           cap, cap < 0 ? errno : 0, cap < 0 ? strerror(errno) : "OK");

    int vm_fd = ioctl(kvm_fd, KVM_CREATE_VM, vm_type);
    if (vm_fd < 0) {
        printf("  KVM_CREATE_VM(type=%lu) failed: errno=%d (%s)\n", vm_type, errno, strerror(errno));
        return;
    }
    int vcpu_fd = ioctl(vm_fd, KVM_CREATE_VCPU, 0);
    if (vcpu_fd < 0) {
        printf("  KVM_CREATE_VCPU failed: errno=%d (%s)\n", errno, strerror(errno));
        close(vm_fd);
        return;
    }
    struct kvm_vcpu_init init;
    memset(&init, 0, sizeof(init));
    ioctl(vm_fd, KVM_ARM_PREFERRED_TARGET, &init);
    init.features[0] |= (1U << KVM_ARM_VCPU_PMU_V3);
    int rc = ioctl(vcpu_fd, KVM_ARM_VCPU_INIT, &init);
    printf("  KVM_ARM_VCPU_INIT(feature=KVM_ARM_VCPU_PMU_V3): rc=%d errno=%d (%s)\n",
           rc, rc < 0 ? errno : 0, rc < 0 ? strerror(errno) : "SUCCESS");

    if (rc == 0) {
        struct kvm_device_attr attr_has = {
            .group = KVM_ARM_VCPU_PMU_V3_CTRL,
            .attr  = KVM_ARM_VCPU_PMU_V3_INIT,
            .addr  = 0
        };
        int has = ioctl(vcpu_fd, KVM_HAS_DEVICE_ATTR, &attr_has);
        printf("  KVM_HAS_DEVICE_ATTR(PMU_V3_INIT): rc=%d errno=%d (%s)\n",
               has, has < 0 ? errno : 0, has < 0 ? strerror(errno) : "SUPPORTED");

        uint32_t pmu_id = (uint32_t)firestorm_pmu_type;
        struct kvm_device_attr attr_pmu = {
            .group = KVM_ARM_VCPU_PMU_V3_CTRL,
            .attr  = KVM_ARM_VCPU_PMU_V3_SET_PMU,
            .addr  = (uint64_t)(uintptr_t)&pmu_id
        };
        int set_pmu = ioctl(vcpu_fd, KVM_SET_DEVICE_ATTR, &attr_pmu);
        printf("  KVM_SET_DEVICE_ATTR(PMU_V3_SET_PMU=%u/firestorm): rc=%d errno=%d (%s)\n",
               pmu_id, set_pmu, set_pmu < 0 ? errno : 0, set_pmu < 0 ? strerror(errno) : "OK");

        uint32_t irq = 23;
        struct kvm_device_attr attr_irq = {
            .group = KVM_ARM_VCPU_PMU_V3_CTRL,
            .attr  = KVM_ARM_VCPU_PMU_V3_IRQ,
            .addr  = (uint64_t)(uintptr_t)&irq
        };
        int set_irq = ioctl(vcpu_fd, KVM_SET_DEVICE_ATTR, &attr_irq);
        printf("  KVM_SET_DEVICE_ATTR(PMU_V3_IRQ=23, no GIC): rc=%d errno=%d (%s)\n",
               set_irq, set_irq < 0 ? errno : 0, set_irq < 0 ? strerror(errno) : "OK");

        int set_init = ioctl(vcpu_fd, KVM_SET_DEVICE_ATTR, &attr_has);
        printf("  KVM_SET_DEVICE_ATTR(PMU_V3_INIT, no GIC):   rc=%d errno=%d (%s)\n",
               set_init, set_init < 0 ? errno : 0, set_init < 0 ? strerror(errno) : "INITIALIZED");
    }
    close(vcpu_fd);
    close(vm_fd);

    /* Fresh VM #2: probe uninitialized vGICv3 -> then initialized vGICv3 + PMU_V3 */
    int vm2 = ioctl(kvm_fd, KVM_CREATE_VM, vm_type);
    if (vm2 >= 0) {
        int vc2 = ioctl(vm2, KVM_CREATE_VCPU, 0);
        struct kvm_create_device gic_dev = { .type = KVM_DEV_TYPE_ARM_VGIC_V3, .flags = 0 };
        int gic_rc = ioctl(vm2, KVM_CREATE_DEVICE, &gic_dev);
        struct kvm_vcpu_init init2;
        memset(&init2, 0, sizeof(init2));
        ioctl(vm2, KVM_ARM_PREFERRED_TARGET, &init2);
        init2.features[0] |= (1U << KVM_ARM_VCPU_PMU_V3);
        int rc2 = ioctl(vc2, KVM_ARM_VCPU_INIT, &init2);
        printf("  [Fresh VM w/ vGICv3] create_vgic3=%d (fd=%u), vcpu_init(PMU_V3)=%d\n",
               gic_rc, gic_rc == 0 ? gic_dev.fd : 0, rc2);
        if (gic_rc == 0 && rc2 == 0) {
            uint32_t pmu_id = (uint32_t)firestorm_pmu_type;
            struct kvm_device_attr a_pmu = {
                .flags = 0, .group = KVM_ARM_VCPU_PMU_V3_CTRL,
                .attr  = KVM_ARM_VCPU_PMU_V3_SET_PMU, .addr = (uint64_t)(uintptr_t)&pmu_id
            };
            uint32_t irq = 23;
            struct kvm_device_attr a_irq = {
                .flags = 0, .group = KVM_ARM_VCPU_PMU_V3_CTRL,
                .attr  = KVM_ARM_VCPU_PMU_V3_IRQ, .addr = (uint64_t)(uintptr_t)&irq
            };
            struct kvm_device_attr a_init = {
                .flags = 0, .group = KVM_ARM_VCPU_PMU_V3_CTRL,
                .attr  = KVM_ARM_VCPU_PMU_V3_INIT, .addr = 0
            };

            /* Probe PMU_V3_INIT while vGICv3 exists but is NOT yet initialized */
            int pre_pmu  = ioctl(vc2, KVM_SET_DEVICE_ATTR, &a_pmu);
            int pre_irq  = ioctl(vc2, KVM_SET_DEVICE_ATTR, &a_irq);
            int pre_init = ioctl(vc2, KVM_SET_DEVICE_ATTR, &a_init);
            int pre_e    = (pre_init < 0) ? errno : 0;
            printf("  [vGICv3 UNINITIALIZED] SET_PMU(%u)=%d | SET_IRQ(23)=%d | PMU_V3_INIT=%d (errno=%d: %s)\n",
                   pmu_id, pre_pmu, pre_irq, pre_init, pre_e, pre_e ? strerror(pre_e) : "OK");

            uint64_t dist_addr = 0x08000000ULL;
            uint64_t redist_addr = 0x080a0000ULL;
            struct kvm_device_attr g_dist = {
                .flags = 0, .group = KVM_DEV_ARM_VGIC_GRP_ADDR,
                .attr = KVM_VGIC_V3_ADDR_TYPE_DIST, .addr = (uint64_t)(uintptr_t)&dist_addr
            };
            struct kvm_device_attr g_redist = {
                .flags = 0, .group = KVM_DEV_ARM_VGIC_GRP_ADDR,
                .attr = KVM_VGIC_V3_ADDR_TYPE_REDIST, .addr = (uint64_t)(uintptr_t)&redist_addr
            };
            struct kvm_device_attr g_init = {
                .flags = 0, .group = KVM_DEV_ARM_VGIC_GRP_CTRL,
                .attr = KVM_DEV_ARM_VGIC_CTRL_INIT, .addr = 0
            };
            (void)ioctl((int)gic_dev.fd, KVM_SET_DEVICE_ATTR, &g_dist);
            (void)ioctl((int)gic_dev.fd, KVM_SET_DEVICE_ATTR, &g_redist);
            int gi = ioctl((int)gic_dev.fd, KVM_SET_DEVICE_ATTR, &g_init);

            int r3 = ioctl(vc2, KVM_SET_DEVICE_ATTR, &a_init);
            int e3 = (r3 < 0) ? errno : 0;
            printf("  [vGICv3 INITIALIZED=%d] PMU_V3_INIT=%d (errno=%d: %s)\n",
                   gi, r3, e3, e3 ? strerror(e3) : "OK");
            close((int)gic_dev.fd);
        }
        close(vc2);
        close(vm2);
    }
    printf("\n");
}

static void bench_vm_create(int kvm_fd, unsigned long vm_type, size_t guest_code_len, const uint8_t *guest_code) {
    printf("--- [3] VM + vCPU Creation Latency (20 iterations, 16 MiB RAM, checked vcpu_fd VCPU_INIT) ---\n");
    uint64_t times[20];
    int vcpu_mmap_size = ioctl(kvm_fd, KVM_GET_VCPU_MMAP_SIZE, 0);

    for (int i = 0; i < 20; i++) {
        void *ram = mmap(NULL, GUEST_RAM_SIZE, PROT_READ | PROT_WRITE,
                         MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (ram == MAP_FAILED) { perror("mmap"); return; }
        memcpy(ram, guest_code, guest_code_len);

        uint64_t t0 = now_ns();
        int vm_fd = ioctl(kvm_fd, KVM_CREATE_VM, vm_type);
        if (vm_fd < 0) { perror("bench KVM_CREATE_VM"); munmap(ram, GUEST_RAM_SIZE); return; }
        struct kvm_userspace_memory_region mem = {
            .slot = 0,
            .flags = KVM_MEM_LOG_DIRTY_PAGES,
            .guest_phys_addr = GUEST_RAM_GPA,
            .memory_size = GUEST_RAM_SIZE,
            .userspace_addr = (uint64_t)(uintptr_t)ram,
        };
        if (ioctl(vm_fd, KVM_SET_USER_MEMORY_REGION, &mem) < 0) {
            perror("bench KVM_SET_USER_MEMORY_REGION");
            close(vm_fd); munmap(ram, GUEST_RAM_SIZE); return;
        }
        int vcpu_fd = ioctl(vm_fd, KVM_CREATE_VCPU, 0);
        if (vcpu_fd < 0) {
            perror("bench KVM_CREATE_VCPU");
            close(vm_fd); munmap(ram, GUEST_RAM_SIZE); return;
        }
        struct kvm_vcpu_init init;
        memset(&init, 0, sizeof(init));
        if (ioctl(vm_fd, KVM_ARM_PREFERRED_TARGET, &init) < 0) {
            perror("bench KVM_ARM_PREFERRED_TARGET");
            close(vcpu_fd); close(vm_fd); munmap(ram, GUEST_RAM_SIZE); return;
        }
        /* Fixed: pass vcpu_fd (not vm_fd!) and verify return code == 0 */
        if (ioctl(vcpu_fd, KVM_ARM_VCPU_INIT, &init) < 0) {
            perror("bench KVM_ARM_VCPU_INIT");
            close(vcpu_fd); close(vm_fd); munmap(ram, GUEST_RAM_SIZE); return;
        }
        void *run = mmap(NULL, (size_t)vcpu_mmap_size, PROT_READ | PROT_WRITE, MAP_SHARED, vcpu_fd, 0);
        uint64_t t1 = now_ns();

        times[i] = t1 - t0;
        if (run != MAP_FAILED) munmap(run, (size_t)vcpu_mmap_size);
        close(vcpu_fd);
        close(vm_fd);
        munmap(ram, GUEST_RAM_SIZE);
    }

    qsort(times, 20, sizeof(uint64_t), cmp_u64);
    printf("  VM+vCPU create+init (verified): min=%.1f us | median=%.1f us | p95=%.1f us | max=%.1f us\n\n",
           (double)times[0] / 1e3, (double)times[10] / 1e3,
           (double)times[18] / 1e3, (double)times[19] / 1e3);
}

static int run_until_ctrl(int vcpu_fd, struct kvm_run *run, uint64_t dev_in_word,
                          uint64_t *mmio_exits_out, uint64_t *ctrl_val_out) {
    uint64_t mmio_exits = 0;
    while (1) {
        int rc = ioctl(vcpu_fd, KVM_RUN, 0);
        if (rc < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (run->exit_reason == KVM_EXIT_MMIO) {
            uint64_t addr = run->mmio.phys_addr;
            mmio_exits++;
            if (addr == MMIO_PING) {
                continue;
            } else if (addr == MMIO_DEV_IN && !run->mmio.is_write) {
                memcpy(run->mmio.data, &dev_in_word, sizeof(dev_in_word));
                continue;
            } else if (addr == MMIO_CTRL && run->mmio.is_write) {
                uint64_t val = 0;
                memcpy(&val, run->mmio.data, sizeof(val));
                if (mmio_exits_out) *mmio_exits_out = mmio_exits;
                if (ctrl_val_out) *ctrl_val_out = val;
                return 0;
            } else {
                fprintf(stderr, "Unexpected MMIO exit: addr=0x%" PRIx64 " is_write=%u len=%u\n",
                        addr, run->mmio.is_write, run->mmio.len);
                return -2;
            }
        } else {
            fprintf(stderr, "Unexpected KVM exit_reason=%u\n", run->exit_reason);
            return -3;
        }
    }
}

static void reset_vcpu_entry(int vcpu_fd) {
    set_reg64(vcpu_fd, CORE_REG_ID(regs.pc), GUEST_RAM_GPA);
    set_reg64(vcpu_fd, CORE_REG_ID(regs.pstate), PSTATE_EL1H_DAIF);
    set_reg64(vcpu_fd, CORE_REG_ID(sp_el1), GUEST_RAM_GPA + 0x3ff0ULL);
    set_reg64(vcpu_fd, CORE_REG_ID(regs.sp), GUEST_RAM_GPA + 0x3ff0ULL);
}

/* [8a] Host-side perf_event_open(exclude_host=1, exclude_kernel=1, exclude_hv=1) on guest EL0t
 * (Mode 3: EL0t compute + 2x EL0->EL1->EL0 svc/eret + unmasked IRQs). Also probes exclude_kernel=0
 * to record perf_event_paranoid gating honestly. */
static int run_guest_el0_pmu_det(int vcpu_fd, struct kvm_run *run, struct guest_ctrl *ctrl,
                                 const char *cluster_lbl, int cpu, int pmu_type,
                                 const char *ev_lbl, uint64_t raw_config,
                                 uint64_t n_iters, uint64_t compute_iters) {
    if (pin_to_cpu(cpu) != 0) {
        printf("  [%s %s] failed to pin to CPU %d\n", cluster_lbl, ev_lbl, cpu);
        return -1;
    }

    struct perf_event_attr attr;
    memset(&attr, 0, sizeof(attr));
    attr.size = sizeof(attr);
    attr.type = (uint32_t)pmu_type;
    attr.config = raw_config;
    attr.disabled = 1;
    attr.exclude_host = 1;
    attr.exclude_guest = 0;
    attr.exclude_kernel = 1;
    attr.exclude_user = 0;
    attr.exclude_hv = 1;
    attr.read_format = PERF_FORMAT_TOTAL_TIME_ENABLED | PERF_FORMAT_TOTAL_TIME_RUNNING;

    int pfd = (int)perf_event_open_sys(&attr, 0, -1, -1, PERF_FLAG_FD_CLOEXEC);
    if (pfd < 0) {
        printf("  [%s %-17s] perf_event_open(exclude_host=1,exclude_kernel=1) FAILED: errno=%d (%s)\n",
               cluster_lbl, ev_lbl, errno, strerror(errno));
        return -1;
    }

    ctrl->mode = 3;
    ctrl->param_count = n_iters;
    ctrl->compute_iters = compute_iters;
    ctrl->seed = 0x517cc1b727220a95ULL;
    ctrl->out_svc_count = 0;
    ctrl->out_irq_count = 0;
    reset_vcpu_entry(vcpu_fd);

    uint64_t *vals = malloc((size_t)n_iters * sizeof(uint64_t));
    if (!vals) { close(pfd); return -1; }

    uint64_t done_iters = 0;
    uint64_t mux_cnt = 0;
    uint64_t t0 = now_ns();

    while (done_iters < n_iters) {
        uint64_t cval = 0;
        if (run_until_ctrl(vcpu_fd, run, 0, NULL, &cval) != 0 || cval != 3) {
            fprintf(stderr, "  Guest EL0 PMU det: expected CTRL=3, got %" PRIu64 "\n", cval);
            free(vals); close(pfd); return -1;
        }

        ioctl(pfd, PERF_EVENT_IOC_RESET, 0);
        ioctl(pfd, PERF_EVENT_IOC_ENABLE, 0);

        if (run_until_ctrl(vcpu_fd, run, 0, NULL, &cval) != 0 || cval != 4) {
            fprintf(stderr, "  Guest EL0 PMU det: expected CTRL=4, got %" PRIu64 "\n", cval);
            ioctl(pfd, PERF_EVENT_IOC_DISABLE, 0);
            free(vals); close(pfd); return -1;
        }

        ioctl(pfd, PERF_EVENT_IOC_DISABLE, 0);
        struct perf_read_fmt rf;
        if (read(pfd, &rf, sizeof(rf)) != (ssize_t)sizeof(rf)) {
            perror("read perf guest");
            free(vals); close(pfd); return -1;
        }
        if (rf.time_running < rf.time_enabled) mux_cnt++;
        vals[done_iters++] = rf.value;
    }

    uint64_t cval = 0;
    if (run_until_ctrl(vcpu_fd, run, 0, NULL, &cval) != 0 || cval != 2) {
        fprintf(stderr, "  Guest EL0 PMU det: expected CTRL=2, got %" PRIu64 "\n", cval);
        free(vals); close(pfd); return -1;
    }
    uint64_t t1 = now_ns();

    uint64_t mn = UINT64_MAX, mx = 0;
    double sum = 0.0;
    for (uint64_t i = 0; i < done_iters; i++) {
        if (vals[i] < mn) mn = vals[i];
        if (vals[i] > mx) mx = vals[i];
        sum += (double)vals[i];
    }
    double mean = sum / (double)done_iters;
    double var = 0.0;
    uint64_t non_min = 0;
    for (uint64_t i = 0; i < done_iters; i++) {
        double d = (double)vals[i] - mean;
        var += d * d;
        if (vals[i] != mn) non_min++;
    }
    double sd = sqrt(var / (double)done_iters);
    uint64_t span = mx - mn;

    printf("  %-10s | %-17s | N=%6" PRIu64 " | min=%6" PRIu64 " max=%6" PRIu64
           " span=%4" PRIu64 " sd=%5.2f | >min:%5" PRIu64 " | svc=%6" PRIu64 " | %.2fs | %s%s\n",
           cluster_lbl, ev_lbl, done_iters, mn, mx, span, sd, non_min,
           ctrl->out_svc_count, (double)(t1 - t0) / 1e9,
           (span == 0 && mn > 0) ? "0-DRIFT" : (mx == 0 ? "ZERO" : "DRIFT!"),
           mux_cnt ? " [MUX]" : "");

    free(vals);
    close(pfd);
    return (ctrl->out_svc_count == 2 * n_iters) ? 0 : -2;
}

/* [8b] Unprivileged guest EL1+EL0 determinism via KVM_ARM_VCPU_PMU_V3 + vGICv3!
 * KVM backs PMEVCNTR0_EL0 (0x21 BR_RETIRED -> Apple 0x8d; 0x08 INST_RETIRED -> Apple 0x8c)
 * with a kernel-side exclude_host=1 perf counter covering FULL guest EL1+EL0 even at paranoid=2. */
static int run_guest_el1_pmuv3_det(int kvm_fd, unsigned long vm_type, int vcpu_mmap_size,
                                   const uint8_t *guest_code, size_t guest_len,
                                   const char *cluster_lbl, int cpu, int pmu_type,
                                   const char *ev_lbl, uint16_t pmuv3_ev,
                                   uint64_t n_iters, uint64_t compute_iters) {
    if (pin_to_cpu(cpu) != 0) {
        printf("  [%s %s] pin to CPU %d failed\n", cluster_lbl, ev_lbl, cpu);
        return -1;
    }

    int vm_fd = ioctl(kvm_fd, KVM_CREATE_VM, vm_type);
    if (vm_fd < 0) { perror("pmuv3 KVM_CREATE_VM"); return -1; }

    uint8_t *ram = mmap(NULL, GUEST_RAM_SIZE, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (ram == MAP_FAILED) { close(vm_fd); return -1; }
    memset(ram, 0, GUEST_RAM_SIZE);
    memcpy(ram, guest_code, guest_len);

    struct kvm_userspace_memory_region mem = {
        .slot = 0, .flags = 0,
        .guest_phys_addr = GUEST_RAM_GPA, .memory_size = GUEST_RAM_SIZE,
        .userspace_addr = (uint64_t)(uintptr_t)ram,
    };
    if (ioctl(vm_fd, KVM_SET_USER_MEMORY_REGION, &mem) < 0) {
        munmap(ram, GUEST_RAM_SIZE); close(vm_fd); return -1;
    }

    struct kvm_create_device gic_dev = { .type = KVM_DEV_TYPE_ARM_VGIC_V3, .flags = 0 };
    if (ioctl(vm_fd, KVM_CREATE_DEVICE, &gic_dev) < 0) {
        perror("pmuv3 create vGICv3"); munmap(ram, GUEST_RAM_SIZE); close(vm_fd); return -1;
    }

    int vcpu_fd = ioctl(vm_fd, KVM_CREATE_VCPU, 0);
    if (vcpu_fd < 0) {
        close((int)gic_dev.fd); munmap(ram, GUEST_RAM_SIZE); close(vm_fd); return -1;
    }

    struct kvm_vcpu_init vinit;
    memset(&vinit, 0, sizeof(vinit));
    ioctl(vm_fd, KVM_ARM_PREFERRED_TARGET, &vinit);
    vinit.features[0] |= (1U << KVM_ARM_VCPU_PSCI_0_2) | (1U << KVM_ARM_VCPU_PMU_V3);
    if (ioctl(vcpu_fd, KVM_ARM_VCPU_INIT, &vinit) < 0) {
        perror("pmuv3 VCPU_INIT");
        close(vcpu_fd); close((int)gic_dev.fd); munmap(ram, GUEST_RAM_SIZE); close(vm_fd); return -1;
    }

    /* Initialize vGICv3 */
    uint64_t dist_addr = 0x08000000ULL, redist_addr = 0x080a0000ULL;
    struct kvm_device_attr g_dist   = { .group = KVM_DEV_ARM_VGIC_GRP_ADDR, .attr = KVM_VGIC_V3_ADDR_TYPE_DIST,   .addr = (uint64_t)(uintptr_t)&dist_addr };
    struct kvm_device_attr g_redist = { .group = KVM_DEV_ARM_VGIC_GRP_ADDR, .attr = KVM_VGIC_V3_ADDR_TYPE_REDIST, .addr = (uint64_t)(uintptr_t)&redist_addr };
    struct kvm_device_attr g_init   = { .group = KVM_DEV_ARM_VGIC_GRP_CTRL, .attr = KVM_DEV_ARM_VGIC_CTRL_INIT,   .addr = 0 };
    (void)ioctl((int)gic_dev.fd, KVM_SET_DEVICE_ATTR, &g_dist);
    (void)ioctl((int)gic_dev.fd, KVM_SET_DEVICE_ATTR, &g_redist);
    (void)ioctl((int)gic_dev.fd, KVM_SET_DEVICE_ATTR, &g_init);

    /* Bind PMUv3 to target cluster's Apple PMU + PPI 23 + init */
    uint32_t pid_u32 = (uint32_t)pmu_type;
    uint32_t irq_u32 = 23;
    struct kvm_device_attr a_pmu  = { .group = KVM_ARM_VCPU_PMU_V3_CTRL, .attr = KVM_ARM_VCPU_PMU_V3_SET_PMU, .addr = (uint64_t)(uintptr_t)&pid_u32 };
    struct kvm_device_attr a_irq  = { .group = KVM_ARM_VCPU_PMU_V3_CTRL, .attr = KVM_ARM_VCPU_PMU_V3_IRQ,     .addr = (uint64_t)(uintptr_t)&irq_u32 };
    struct kvm_device_attr a_init = { .group = KVM_ARM_VCPU_PMU_V3_CTRL, .attr = KVM_ARM_VCPU_PMU_V3_INIT,    .addr = 0 };
    if (ioctl(vcpu_fd, KVM_SET_DEVICE_ATTR, &a_pmu) < 0 ||
        ioctl(vcpu_fd, KVM_SET_DEVICE_ATTR, &a_irq) < 0 ||
        ioctl(vcpu_fd, KVM_SET_DEVICE_ATTR, &a_init) < 0) {
        perror("pmuv3 setup");
        close(vcpu_fd); close((int)gic_dev.fd); munmap(ram, GUEST_RAM_SIZE); close(vm_fd); return -1;
    }

    struct kvm_run *run = mmap(NULL, (size_t)vcpu_mmap_size, PROT_READ | PROT_WRITE, MAP_SHARED, vcpu_fd, 0);
    if (run == MAP_FAILED) {
        close(vcpu_fd); close((int)gic_dev.fd); munmap(ram, GUEST_RAM_SIZE); close(vm_fd); return -1;
    }

    struct guest_ctrl *ctrl = (struct guest_ctrl *)(ram + CTRL_OFF);
    ctrl->mode = 5;
    ctrl->param_count = n_iters;
    ctrl->compute_iters = compute_iters;
    ctrl->seed = (0x517cc1b727220000ULL | (uint64_t)pmuv3_ev);
    ctrl->out_svc_count = 0;
    ctrl->out_irq_count = 0;
    reset_vcpu_entry(vcpu_fd);

    uint64_t *vals = malloc((size_t)n_iters * sizeof(uint64_t));
    if (!vals) {
        munmap(run, (size_t)vcpu_mmap_size); close(vcpu_fd); close((int)gic_dev.fd); munmap(ram, GUEST_RAM_SIZE); close(vm_fd);
        return -1;
    }

    uint64_t done = 0;
    uint64_t t0 = now_ns();
    while (done < n_iters) {
        uint64_t cval = 0;
        if (run_until_ctrl(vcpu_fd, run, 0, NULL, &cval) != 0 || cval != 4) {
            fprintf(stderr, "  PMUv3 det: expected CTRL=4, got %" PRIu64 "\n", cval);
            break;
        }
        vals[done++] = ctrl->out_pmu_val;
    }
    uint64_t cval = 0;
    (void)run_until_ctrl(vcpu_fd, run, 0, NULL, &cval);
    uint64_t t1 = now_ns();

    uint64_t mn = UINT64_MAX, mx = 0;
    double sum = 0.0;
    for (uint64_t i = 0; i < done; i++) {
        if (vals[i] < mn) mn = vals[i];
        if (vals[i] > mx) mx = vals[i];
        sum += (double)vals[i];
    }
    double mean = done ? sum / (double)done : 0.0;
    double var = 0.0;
    uint64_t non_min = 0;
    for (uint64_t i = 0; i < done; i++) {
        double d = (double)vals[i] - mean;
        var += d * d;
        if (vals[i] != mn) non_min++;
    }
    double sd = done ? sqrt(var / (double)done) : 0.0;
    uint64_t span = (done > 0) ? (mx - mn) : 0;

    printf("  %-10s | %-17s | N=%6" PRIu64 " | min=%6" PRIu64 " max=%6" PRIu64
           " span=%4" PRIu64 " sd=%5.2f | >min:%5" PRIu64 " | svc=%6" PRIu64 " | %.2fs | %s\n",
           cluster_lbl, ev_lbl, done, mn, mx, span, sd, non_min,
           ctrl->out_svc_count, (double)(t1 - t0) / 1e9,
           (done == n_iters && span == 0 && mn > 0) ? "0-DRIFT" : (mx == 0 ? "ZERO" : "DRIFT!"));
    if (pmuv3_ev == 0x21 && cpu == 4) {
        uint64_t n_ctrs = (ctrl->out_pmcr >> 11) & 0x1fULL;
        printf("    (Guest PMUv3 caps: PMCR_EL0=0x%" PRIx64 " [N=%" PRIu64 " ctrs] | PMCEID0=0x%016" PRIx64 " | PMCEID1=0x%016" PRIx64 ")\n",
               ctrl->out_pmcr, n_ctrs, ctrl->out_pmceid0, ctrl->out_pmceid1);
    }

    int rc = (done == n_iters && ctrl->out_svc_count == 2 * n_iters) ? 0 : -1;
    free(vals);
    munmap(run, (size_t)vcpu_mmap_size);
    close(vcpu_fd);
    close((int)gic_dev.fd);
    munmap(ram, GUEST_RAM_SIZE);
    close(vm_fd);
    return rc;
}

/* [9] Guest-only PMI overflow skid under KVM (exclude_host=1, exclude_kernel=1, sample_period=20000 + SIGRTMIN) */
static void run_guest_pmi_skid(int vcpu_fd, struct kvm_run *run, struct guest_ctrl *ctrl,
                               const char *cluster_lbl, int cpu, int pmu_type,
                               uint64_t period, int n_trials) {
    if (pin_to_cpu(cpu) != 0) {
        printf("  [%s] pin to CPU %d failed\n", cluster_lbl, cpu);
        return;
    }

    struct sigaction sa, old_sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = pmi_sig_handler;
    sa.sa_flags = SA_SIGINFO; /* NO SA_RESTART: force KVM_RUN to exit with EINTR on PMI! */
    sigemptyset(&sa.sa_mask);
    sigaction(SIGRTMIN, &sa, &old_sa);

    long page_size = sysconf(_SC_PAGESIZE);
    size_t mmap_len = 2 * (size_t)page_size;
    size_t data_sz = (size_t)page_size;

    struct perf_event_attr attr;
    memset(&attr, 0, sizeof(attr));
    attr.size = sizeof(attr);
    attr.type = (uint32_t)pmu_type;
    attr.config = 0x8d;
    attr.sample_period = period;
    attr.sample_type = PERF_SAMPLE_IP | PERF_SAMPLE_READ;
    attr.disabled = 1;
    attr.exclude_host = 1;
    attr.exclude_guest = 0;
    attr.exclude_kernel = 1;
    attr.exclude_user = 0;
    attr.exclude_hv = 1;
    attr.wakeup_events = 1;

    int probe_fd = (int)perf_event_open_sys(&attr, 0, -1, -1, PERF_FLAG_FD_CLOEXEC);
    if (probe_fd < 0) {
        printf("  %-10s | perf_event_open(exclude_host=1, exclude_kernel=1, sample_period=%" PRIu64 ") FAILED: errno=%d (%s)\n",
               cluster_lbl, period, errno, strerror(errno));
        sigaction(SIGRTMIN, &old_sa, NULL);
        return;
    }
    close(probe_fd);

    ctrl->mode = 4;
    ctrl->param_count = (uint64_t)n_trials;
    ctrl->compute_iters = 15000; /* ~45,000+ guest EL0 branches + 14 svc/eret per trial */
    ctrl->seed = 0xCAFEBABE55551111ULL;
    ctrl->out_svc_count = 0;
    reset_vcpu_entry(vcpu_fd);

    int64_t *ring_skids  = malloc((size_t)n_trials * sizeof(int64_t));
    int64_t *eintr_skids = malloc((size_t)n_trials * sizeof(int64_t));
    int got_ring = 0, got_eintr = 0, no_eintr = 0;
    int anom_gt100 = 0, anom_w_csw = 0, norm_w_csw = 0;
    int64_t norm_max = INT64_MIN;

    pid_t tid = (pid_t)syscall(SYS_gettid);
    uint64_t t0 = now_ns();

    for (int i = 0; i < n_trials; i++) {
        uint64_t cval = 0;
        if (run_until_ctrl(vcpu_fd, run, 0, NULL, &cval) != 0 || cval != 3) {
            fprintf(stderr, "  Guest PMI skid: expected CTRL=3 on trial %d, got %" PRIu64 "\n", i, cval);
            break;
        }

        int sfd = (int)perf_event_open_sys(&attr, 0, -1, -1, PERF_FLAG_FD_CLOEXEC);
        if (sfd < 0) break;
        void *sring = mmap(NULL, mmap_len, PROT_READ | PROT_WRITE, MAP_SHARED, sfd, 0);
        if (sring == MAP_FAILED) { close(sfd); break; }
        struct perf_event_mmap_page *smeta = (struct perf_event_mmap_page *)sring;
        uint8_t *sdata = (uint8_t *)sring + page_size;

        struct f_owner_ex owner = { .type = F_OWNER_TID, .pid = tid };
        fcntl(sfd, F_SETOWN_EX, &owner);
        fcntl(sfd, F_SETSIG, SIGRTMIN);
        fcntl(sfd, F_SETFL, fcntl(sfd, F_GETFL, 0) | O_ASYNC);

        struct rusage ru0, ru1;
        getrusage(RUSAGE_THREAD, &ru0);
        g_pmi_sig_count = 0;
        ioctl(sfd, PERF_EVENT_IOC_ENABLE, 0);

        bool hit_eintr = false;
        bool trial_ended = false;
        while (!hit_eintr && !trial_ended) {
            int rc = ioctl(vcpu_fd, KVM_RUN, 0);
            if (rc < 0 && errno == EINTR) {
                if (g_pmi_sig_count > 0) {
                    hit_eintr = true;
                }
            } else if (rc == 0 && run->exit_reason == KVM_EXIT_MMIO &&
                       run->mmio.phys_addr == MMIO_CTRL && run->mmio.is_write) {
                uint64_t val = 0;
                memcpy(&val, run->mmio.data, sizeof(val));
                if (val == 4) trial_ended = true;
            } else if (rc < 0) {
                break;
            }
        }

        ioctl(sfd, PERF_EVENT_IOC_DISABLE, 0);
        getrusage(RUSAGE_THREAD, &ru1);
        long csw = (ru1.ru_nivcsw - ru0.ru_nivcsw) + (ru1.ru_nvcsw - ru0.ru_nvcsw);
        uint64_t total_count = 0;
        (void)read(sfd, &total_count, sizeof(total_count));

        if (hit_eintr) {
            int64_t sk = (int64_t)total_count - (int64_t)period;
            eintr_skids[got_eintr++] = sk;
            if (sk > 100) {
                anom_gt100++;
                if (csw > 0) anom_w_csw++;
            } else {
                if (sk > norm_max) norm_max = sk;
                if (csw > 0) norm_w_csw++;
            }
        } else {
            no_eintr++;
        }

        uint64_t h = __atomic_load_n(&smeta->data_head, __ATOMIC_ACQUIRE);
        uint64_t t = smeta->data_tail;
        while (t < h) {
            struct perf_event_header hdr;
            for (size_t k = 0; k < sizeof(hdr); k++)
                ((uint8_t *)&hdr)[k] = sdata[(t + k) % data_sz];
            if (hdr.size == 0) break;
            if (hdr.type == PERF_RECORD_SAMPLE && hdr.size >= sizeof(hdr) + 16) {
                uint64_t rec[2];
                for (size_t k = 0; k < sizeof(rec); k++)
                    ((uint8_t *)rec)[k] = sdata[(t + sizeof(hdr) + k) % data_sz];
                ring_skids[got_ring++] = (int64_t)rec[1] - (int64_t)period;
                break;
            }
            t += hdr.size;
        }

        munmap(sring, mmap_len);
        close(sfd);

        if (!trial_ended) {
            if (run_until_ctrl(vcpu_fd, run, 0, NULL, &cval) != 0 || cval != 4) {
                break;
            }
        }
    }

    uint64_t cval = 0;
    (void)run_until_ctrl(vcpu_fd, run, 0, NULL, &cval);
    uint64_t t1 = now_ns();

    if (got_ring > 0) {
        qsort(ring_skids, (size_t)got_ring, sizeof(int64_t), cmp_i64);
        double rsum = 0.0;
        for (int i = 0; i < got_ring; i++) rsum += (double)ring_skids[i];
        printf("  %-10s | Ring PERF_SAMPLE_READ  (n=%3d): min=%+5" PRId64 " p50=%+5" PRId64
               " p99=%+6" PRId64 " max=%+7" PRId64 " mean=%+7.1f\n",
               cluster_lbl, got_ring, ring_skids[0], ring_skids[got_ring / 2],
               ring_skids[(got_ring * 99) / 100], ring_skids[got_ring - 1],
               rsum / (double)got_ring);
    } else {
        printf("  %-10s | Ring PERF_SAMPLE_READ: 0 samples collected!\n", cluster_lbl);
    }

    if (got_eintr > 0) {
        qsort(eintr_skids, (size_t)got_eintr, sizeof(int64_t), cmp_i64);
        double esum = 0.0;
        for (int i = 0; i < got_eintr; i++) esum += (double)eintr_skids[i];
        printf("  %-10s | KVM_RUN SIGRTMIN EINTR (n=%3d, miss=%d): min=%+5" PRId64 " p50=%+5" PRId64
               " norm_max=%+4" PRId64 " all_max=%+7" PRId64 " | >100:%d (w/csw:%d, norm_csw:%d) (%.2fs)\n",
               cluster_lbl, got_eintr, no_eintr, eintr_skids[0], eintr_skids[got_eintr / 2],
               norm_max == INT64_MIN ? 0 : norm_max, eintr_skids[got_eintr - 1],
               anom_gt100, anom_w_csw, norm_w_csw, (double)(t1 - t0) / 1e9);
    } else {
        printf("  %-10s | KVM_RUN SIGRTMIN EINTR: 0 EINTRs (missed=%d, %.2fs)\n",
               cluster_lbl, no_eintr, (double)(t1 - t0) / 1e9);
    }

    free(ring_skids);
    free(eintr_skids);
    sigaction(SIGRTMIN, &old_sa, NULL);
}

int main(int argc, char **argv) {
    const char *guest_path = (argc > 1) ? argv[1] : "guest.bin";

    printf("================================================================================\n");
    printf("KÖL Stress Test #2: Real Apple M1 /dev/kvm Micro-Hypervisor & Guest-Only PMU\n");
    printf("================================================================================\n");

    int p_pmu_type = read_pmu_type("apple_firestorm_pmu");
    int e_pmu_type = read_pmu_type("apple_icestorm_pmu");
    pin_to_cpu(4);

    int gfd = open(guest_path, O_RDONLY);
    if (gfd < 0) {
        fprintf(stderr, "ERROR: cannot open guest binary '%s': %s\n", guest_path, strerror(errno));
        return 1;
    }
    struct stat st;
    fstat(gfd, &st);
    size_t guest_len = (size_t)st.st_size;
    uint8_t *guest_code = malloc(guest_len);
    if (read(gfd, guest_code, guest_len) != (ssize_t)guest_len) {
        fprintf(stderr, "ERROR: short read on %s\n", guest_path);
        return 1;
    }
    close(gfd);

    int kvm_fd = open("/dev/kvm", O_RDWR | O_CLOEXEC);
    if (kvm_fd < 0) {
        fprintf(stderr, "ERROR: open(/dev/kvm) failed: errno=%d (%s)\n", errno, strerror(errno));
        return 1;
    }

    int api = ioctl(kvm_fd, KVM_GET_API_VERSION, 0);
    int vcpu_mmap_size = ioctl(kvm_fd, KVM_GET_VCPU_MMAP_SIZE, 0);
    long host_pg = sysconf(_SC_PAGESIZE);
    uint64_t host_cntfrq = read_host_cntfrq();

    printf("--- [1] KVM Hardware & Kernel Capabilities (Pinned to P-core CPU 4) ---\n");
    printf("  KVM API version:                 %d\n", api);
    printf("  Host page size:                  %ld B | vcpu_mmap_size=%d B\n", host_pg, vcpu_mmap_size);
    printf("  Host CNTFRQ_EL0:                 %" PRIu64 " Hz (%.2f ns/tick)\n",
           host_cntfrq, 1e9 / (double)host_cntfrq);
    printf("  Dynamic Apple PMU types (sysfs): firestorm=%d | icestorm=%d\n", p_pmu_type, e_pmu_type);
    int ipa_bits = ioctl(kvm_fd, KVM_CHECK_EXTENSION, KVM_CAP_ARM_VM_IPA_SIZE);
    unsigned long vm_type = (ipa_bits > 0) ? KVM_VM_TYPE_ARM_IPA_SIZE((unsigned long)ipa_bits) : 0UL;
    printf("  KVM_CAP_ARM_VM_IPA_SIZE:         %d bits (explicit vm_type=%lu required on M1)\n",
           ipa_bits, vm_type);
    int probe_default = ioctl(kvm_fd, KVM_CREATE_VM, 0);
    if (probe_default < 0) {
        printf("  KVM_CREATE_VM(0) check:          errno=%d (%s) [confirms 36-bit M1 IPA rejects default 40-bit]\n",
               errno, strerror(errno));
    } else {
        close(probe_default);
    }
    printf("  KVM_CAP_NR_VCPUS / MAX_VCPUS:    %d / %d\n",
           ioctl(kvm_fd, KVM_CHECK_EXTENSION, KVM_CAP_NR_VCPUS),
           ioctl(kvm_fd, KVM_CHECK_EXTENSION, KVM_CAP_MAX_VCPUS));
    printf("  KVM_CAP_ONE_REG:                 %d\n", ioctl(kvm_fd, KVM_CHECK_EXTENSION, KVM_CAP_ONE_REG));
    printf("  KVM_CAP_ARM_PSCI_0_2:            %d\n", ioctl(kvm_fd, KVM_CHECK_EXTENSION, KVM_CAP_ARM_PSCI_0_2));
    printf("  KVM_CAP_ARM_PTRAUTH_ADDRESS/GEN: %d / %d\n",
           ioctl(kvm_fd, KVM_CHECK_EXTENSION, KVM_CAP_ARM_PTRAUTH_ADDRESS),
           ioctl(kvm_fd, KVM_CHECK_EXTENSION, KVM_CAP_ARM_PTRAUTH_GENERIC));
    int cap_dirty_ring = ioctl(kvm_fd, KVM_CHECK_EXTENSION, KVM_CAP_DIRTY_LOG_RING);
    int cap_dirty_ring_ar = ioctl(kvm_fd, KVM_CHECK_EXTENSION, KVM_CAP_DIRTY_LOG_RING_ACQ_REL);
    int cap_dirty_ring_bm = ioctl(kvm_fd, KVM_CHECK_EXTENSION, KVM_CAP_DIRTY_LOG_RING_WITH_BITMAP);
    int cap_manual_prot = ioctl(kvm_fd, KVM_CHECK_EXTENSION, KVM_CAP_MANUAL_DIRTY_LOG_PROTECT2);
    printf("  KVM_CAP_DIRTY_LOG_RING:          %d (ACQ_REL=%d, WITH_BITMAP=%d)\n",
           cap_dirty_ring, cap_dirty_ring_ar, cap_dirty_ring_bm);
    printf("  KVM_CAP_MANUAL_DIRTY_LOG_PROT2:  0x%x\n", cap_manual_prot);
    printf("  Guest binary loaded:             %s (%zu bytes, incl. 2KB VBAR_EL1 table)\n\n", guest_path, guest_len);

    if (p_pmu_type > 0) {
        probe_pmu_v3(kvm_fd, vm_type, p_pmu_type);
    }

    bench_vm_create(kvm_fd, vm_type, guest_len, guest_code);

    int vm_fd = ioctl(kvm_fd, KVM_CREATE_VM, vm_type);
    if (vm_fd < 0) { perror("KVM_CREATE_VM"); return 1; }

    bool use_manual_protect = false;
    if (cap_manual_prot & KVM_DIRTY_LOG_MANUAL_PROTECT_ENABLE) {
        struct kvm_enable_cap cap = {
            .cap = KVM_CAP_MANUAL_DIRTY_LOG_PROTECT2,
            .args = { KVM_DIRTY_LOG_MANUAL_PROTECT_ENABLE |
                      (cap_manual_prot & KVM_DIRTY_LOG_INITIALLY_SET ? KVM_DIRTY_LOG_INITIALLY_SET : 0) }
        };
        if (ioctl(vm_fd, KVM_ENABLE_CAP, &cap) == 0) {
            use_manual_protect = true;
        }
    }

    uint8_t *guest_ram = mmap(NULL, GUEST_RAM_SIZE, PROT_READ | PROT_WRITE,
                              MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    uint8_t *snap_ram  = mmap(NULL, GUEST_RAM_SIZE, PROT_READ | PROT_WRITE,
                              MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (guest_ram == MAP_FAILED || snap_ram == MAP_FAILED) {
        perror("mmap guest/snap ram");
        return 1;
    }
    memset(guest_ram, 0, GUEST_RAM_SIZE);
    memset(snap_ram, 0, GUEST_RAM_SIZE);
    memcpy(guest_ram, guest_code, guest_len);

    struct kvm_userspace_memory_region mem = {
        .slot = 0,
        .flags = KVM_MEM_LOG_DIRTY_PAGES,
        .guest_phys_addr = GUEST_RAM_GPA,
        .memory_size = GUEST_RAM_SIZE,
        .userspace_addr = (uint64_t)(uintptr_t)guest_ram,
    };
    if (ioctl(vm_fd, KVM_SET_USER_MEMORY_REGION, &mem) < 0) {
        perror("KVM_SET_USER_MEMORY_REGION");
        return 1;
    }

    int vcpu_fd = ioctl(vm_fd, KVM_CREATE_VCPU, 0);
    if (vcpu_fd < 0) { perror("KVM_CREATE_VCPU"); return 1; }

    struct kvm_vcpu_init vinit;
    memset(&vinit, 0, sizeof(vinit));
    ioctl(vm_fd, KVM_ARM_PREFERRED_TARGET, &vinit);
    vinit.features[0] |= (1U << KVM_ARM_VCPU_PSCI_0_2);
    if (ioctl(vcpu_fd, KVM_ARM_VCPU_INIT, &vinit) < 0) {
        perror("KVM_ARM_VCPU_INIT");
        return 1;
    }

    struct kvm_run *run = mmap(NULL, (size_t)vcpu_mmap_size, PROT_READ | PROT_WRITE,
                               MAP_SHARED, vcpu_fd, 0);
    if (run == MAP_FAILED) { perror("mmap kvm_run"); return 1; }

    struct guest_ctrl *ctrl = (struct guest_ctrl *)(guest_ram + CTRL_OFF);

    /* [4] Measure MMIO VM-exit and HVC SMCCC_VERSION latency */
    printf("--- [4] VM-Exit & Hypercall Round-Trip Latency ---\n");
    {
        const uint64_t N_MMIO = 10000;
        ctrl->mode = 0;
        ctrl->param_count = N_MMIO;
        reset_vcpu_entry(vcpu_fd);
        uint64_t exits = 0, cval = 0;
        uint64_t t0 = now_ns();
        if (run_until_ctrl(vcpu_fd, run, 0, &exits, &cval) != 0) {
            fprintf(stderr, "Mode 0 failed\n");
            return 1;
        }
        uint64_t t1 = now_ns();
        double ns_per_exit = (double)(t1 - t0) / (double)exits;
        printf("  MMIO userspace VM-exit (%" PRIu64 " exits):  %.1f ns/exit (%.2f us/exit) [%.2fM exits/s]\n",
               exits, ns_per_exit, ns_per_exit / 1e3, 1e3 / ns_per_exit);

        const uint64_t N_HVC = 100000;
        ctrl->mode = 2;
        ctrl->param_count = N_HVC;
        ctrl->out_hvc_ret = 0;
        reset_vcpu_entry(vcpu_fd);
        t0 = now_ns();
        if (run_until_ctrl(vcpu_fd, run, 0, &exits, &cval) != 0) {
            fprintf(stderr, "Mode 2 failed\n");
            return 1;
        }
        t1 = now_ns();
        double ns_per_hvc = (double)(t1 - t0) / (double)N_HVC;
        printf("  HVC #0 SMCCC_VERSION (%" PRIu64 " calls):  %.1f ns/call (KVM/VHE exit upper bound, ret=0x%" PRIx64 ")\n\n",
               N_HVC, ns_per_hvc, ctrl->out_hvc_ret);
    }

    /* [5] Full vCPU register inventory */
    printf("--- [5] vCPU Architectural & System Register Snapshot Inventory ---\n");
    struct vcpu_snapshot full_snap;
    if (vcpu_snapshot_init(vcpu_fd, &full_snap) != 0) {
        perror("vcpu_snapshot_init");
        return 1;
    }
    uint64_t t_fs0 = now_ns();
    for (int i = 0; i < 100; i++) vcpu_snapshot_save(vcpu_fd, &full_snap);
    uint64_t t_fs1 = now_ns();
    for (int i = 0; i < 100; i++) vcpu_snapshot_restore(vcpu_fd, &full_snap);
    uint64_t t_fs2 = now_ns();

    struct core_snapshot core_snap;
    uint64_t t_cs0 = now_ns();
    for (int i = 0; i < 100; i++) core_snapshot_save(vcpu_fd, &core_snap);
    uint64_t t_cs1 = now_ns();
    for (int i = 0; i < 100; i++) core_snapshot_restore(vcpu_fd, &core_snap, true);
    uint64_t t_cs2 = now_ns();

    printf("  KVM_GET_REG_LIST: listed=%zu | readable=%zu | writable(restorable)=%zu | has_CNTVCT=%s\n",
           full_snap.total_listed, full_snap.readable, full_snap.restorable,
           core_snap.has_cntvct ? "YES" : "NO");
    printf("  Full reg set (%zu regs):   save=%.1f us | restore=%.1f us\n",
           full_snap.restorable, (double)(t_fs1 - t_fs0) / 100.0 / 1e3, (double)(t_fs2 - t_fs1) / 100.0 / 1e3);
    printf("  Core reg set (36 regs):    save=%.1f us | restore=%.1f us\n\n",
           (double)(t_cs1 - t_cs0) / 100.0 / 1e3, (double)(t_cs2 - t_cs1) / 100.0 / 1e3);

    uint64_t dirty_bitmap[NUM_GUEST_PAGES / 64];

    /* [6] Eager-Copy Snapshot + Selective 16 KB Dirty-Page Restore Latency (NOT CoW fork!) */
    printf("--- [6] Eager-Copy Dirty-Page Restore Latency (16 MiB RAM, NOT CoW fork, manual_protect2=%s) ---\n",
           use_manual_protect ? "ON" : "OFF");
    {
        /* Honestly time the eager full-RAM baseline snapshot memcpy! */
        uint64_t snap_ns[31];
        for (int i = 0; i < 31; i++) {
            uint64_t ts0 = now_ns();
            memcpy(snap_ram, guest_ram, GUEST_RAM_SIZE);
            uint64_t ts1 = now_ns();
            snap_ns[i] = ts1 - ts0;
        }
        qsort(snap_ns, 31, sizeof(uint64_t), cmp_u64);
        double med_snap_us = (double)snap_ns[15] / 1e3;
        double gb_s = ((double)GUEST_RAM_SIZE / (1024.0 * 1024.0 * 1024.0)) / (med_snap_us / 1e6);
        printf("  Baseline eager snapshot memcpy (16 MiB, n=31): median=%.1f us (%.2f GiB/s; scales linearly w/ RAM!)\n",
               med_snap_us, gb_s);
    }
    printf("  %-6s | %-8s | %9s | %10s | %9s | %9s | %9s | %11s | %12s\n",
           "DirtyD", "BitmapOn", "GetDirty", "MemRestore", "ClearLog", "CoreRegs", "FullRegs", "Total(Core)", "Total(Full)");
    printf("  -------+----------+-----------+------------+-----------+-----------+-----------+-------------+-------------\n");

    const uint64_t dirty_counts[] = { 1, 10, 100, 1000 };
    const int N_BENCH = 31;

    for (size_t di = 0; di < sizeof(dirty_counts)/sizeof(dirty_counts[0]); di++) {
        uint64_t D = dirty_counts[di];

        memset(guest_ram + PAGE_SIZE_16K, 0, GUEST_RAM_SIZE - PAGE_SIZE_16K);
        ctrl->mode = 1;
        ctrl->param_count = D;
        ctrl->compute_iters = 1000;
        ctrl->seed = 0x517cc1b727220a95ULL;
        reset_vcpu_entry(vcpu_fd);

        uint64_t cval = 0;
        if (run_until_ctrl(vcpu_fd, run, 0xCAFEBABE12345678ULL, NULL, &cval) != 0 || cval != 1) {
            fprintf(stderr, "Failed to reach checkpoint S0 (cval=%" PRIu64 ")\n", cval);
            return 1;
        }

        memcpy(snap_ram, guest_ram, GUEST_RAM_SIZE);
        vcpu_snapshot_save(vcpu_fd, &full_snap);
        core_snapshot_save(vcpu_fd, &core_snap);

        struct kvm_dirty_log dlog = { .slot = 0, .dirty_bitmap = dirty_bitmap };
        ioctl(vm_fd, KVM_GET_DIRTY_LOG, &dlog);
        if (use_manual_protect) {
            struct kvm_clear_dirty_log clog = {
                .slot = 0, .num_pages = NUM_GUEST_PAGES, .first_page = 0, .dirty_bitmap = dirty_bitmap
            };
            memset(dirty_bitmap, 0xff, sizeof(dirty_bitmap));
            ioctl(vm_fd, KVM_CLEAR_DIRTY_LOG, &clog);
        }

        uint64_t t_get[31], t_mem[31], t_clr[31], t_creg[31], t_freg[31];
        uint64_t t_tot_core[31], t_tot_full[31];
        uint64_t last_pop = 0;

        for (int iter = 0; iter < N_BENCH; iter++) {
            if (run_until_ctrl(vcpu_fd, run, 0xCAFEBABE12345678ULL, NULL, &cval) != 0 || cval != 2) {
                fprintf(stderr, "Branch run failed\n");
                return 1;
            }

            memset(dirty_bitmap, 0, sizeof(dirty_bitmap));
            uint64_t t0 = now_ns();
            if (ioctl(vm_fd, KVM_GET_DIRTY_LOG, &dlog) < 0) { perror("KVM_GET_DIRTY_LOG"); return 1; }
            uint64_t t1 = now_ns();

            uint64_t pop = 0;
            for (size_t w = 0; w < NUM_GUEST_PAGES / 64; w++) {
                uint64_t bits = dirty_bitmap[w];
                while (bits) {
                    int b = __builtin_ctzll(bits);
                    size_t pg = w * 64 + (size_t)b;
                    memcpy(guest_ram + pg * PAGE_SIZE_16K, snap_ram + pg * PAGE_SIZE_16K, PAGE_SIZE_16K);
                    bits &= bits - 1;
                    pop++;
                }
            }
            uint64_t t2 = now_ns();

            if (use_manual_protect) {
                struct kvm_clear_dirty_log clog = {
                    .slot = 0, .num_pages = NUM_GUEST_PAGES, .first_page = 0, .dirty_bitmap = dirty_bitmap
                };
                if (ioctl(vm_fd, KVM_CLEAR_DIRTY_LOG, &clog) < 0) {
                    perror("KVM_CLEAR_DIRTY_LOG");
                    return 1;
                }
            }
            uint64_t t3 = now_ns();

            vcpu_snapshot_restore(vcpu_fd, &full_snap);
            uint64_t t4 = now_ns();
            core_snapshot_restore(vcpu_fd, &core_snap, true);
            uint64_t t5 = now_ns();

            t_get[iter]      = t1 - t0;
            t_mem[iter]      = t2 - t1;
            t_clr[iter]      = t3 - t2;
            t_freg[iter]     = t4 - t3;
            t_creg[iter]     = t5 - t4;
            t_tot_core[iter] = (t3 - t0) + (t5 - t4);
            t_tot_full[iter] = (t4 - t0);
            last_pop = pop;
        }

        qsort(t_get,      N_BENCH, sizeof(uint64_t), cmp_u64);
        qsort(t_mem,      N_BENCH, sizeof(uint64_t), cmp_u64);
        qsort(t_clr,      N_BENCH, sizeof(uint64_t), cmp_u64);
        qsort(t_creg,     N_BENCH, sizeof(uint64_t), cmp_u64);
        qsort(t_freg,     N_BENCH, sizeof(uint64_t), cmp_u64);
        qsort(t_tot_core, N_BENCH, sizeof(uint64_t), cmp_u64);
        qsort(t_tot_full, N_BENCH, sizeof(uint64_t), cmp_u64);

        printf("  %-6" PRIu64 " | %4" PRIu64 "/1024 | %6.2f us | %7.2f us | %6.2f us | %6.2f us | %6.2f us | %8.2f us | %9.2f us\n",
               D, last_pop,
               (double)t_get[N_BENCH / 2] / 1e3,
               (double)t_mem[N_BENCH / 2] / 1e3,
               (double)t_clr[N_BENCH / 2] / 1e3,
               (double)t_creg[N_BENCH / 2] / 1e3,
               (double)t_freg[N_BENCH / 2] / 1e3,
               (double)t_tot_core[N_BENCH / 2] / 1e3,
               (double)t_tot_full[N_BENCH / 2] / 1e3);
    }
    printf("  (BitmapOn = D+1 pages; Total(Core/Full) = true end-to-end median incl. 36 or 257 regs; excludes vGIC/device/re-entry)\n\n");

    /* [7] Dirty-Page Restore Completeness & Fault-Injection Isolation (pure-function guest, CNTVCT masked) */
    printf("--- [7] Dirty-Page Restore Completeness & Cross-Timeline Isolation (CNTVCT masked) ---\n");
    {
        memset(guest_ram + PAGE_SIZE_16K, 0, GUEST_RAM_SIZE - PAGE_SIZE_16K);
        ctrl->mode = 1;
        ctrl->param_count = 100;
        ctrl->compute_iters = 50000;
        ctrl->seed = 0xCAFE0123456789ABULL;
        reset_vcpu_entry(vcpu_fd);

        uint64_t cval = 0;
        if (run_until_ctrl(vcpu_fd, run, 0, NULL, &cval) != 0 || cval != 1) {
            fprintf(stderr, "Det test: failed to reach S0\n");
            return 1;
        }

        memcpy(snap_ram, guest_ram, GUEST_RAM_SIZE);
        vcpu_snapshot_save(vcpu_fd, &full_snap);
        core_snapshot_save(vcpu_fd, &core_snap);

        struct kvm_dirty_log dlog = { .slot = 0, .dirty_bitmap = dirty_bitmap };
        ioctl(vm_fd, KVM_GET_DIRTY_LOG, &dlog);
        if (use_manual_protect) {
            memset(dirty_bitmap, 0xff, sizeof(dirty_bitmap));
            struct kvm_clear_dirty_log clog = {
                .slot = 0, .num_pages = NUM_GUEST_PAGES, .first_page = 0, .dirty_bitmap = dirty_bitmap
            };
            ioctl(vm_fd, KVM_CLEAR_DIRTY_LOG, &clog);
        }

        const char *tl_names[4] = {
            "Timeline A   (clean #1)    ",
            "Timeline A'  (clean replay)",
            "Timeline B   (FAULT inject)",
            "Timeline A'' (post-fault)  "
        };
        const uint64_t inputs[4] = {
            0xCAFEBABE12345678ULL,
            0xCAFEBABE12345678ULL,
            0xDEADBEEF0000BAD1ULL,
            0xCAFEBABE12345678ULL
        };
        uint64_t ram_hash_no_timer[4], ram_hash_raw[4], reg_hash[4], guest_out[4];
        uint64_t cntvct_start[4], cntvct_delta[4];

        for (int t = 0; t < 4; t++) {
            if (t > 0) {
                memset(dirty_bitmap, 0, sizeof(dirty_bitmap));
                ioctl(vm_fd, KVM_GET_DIRTY_LOG, &dlog);
                for (size_t w = 0; w < NUM_GUEST_PAGES / 64; w++) {
                    uint64_t bits = dirty_bitmap[w];
                    while (bits) {
                        int b = __builtin_ctzll(bits);
                        size_t pg = w * 64 + (size_t)b;
                        memcpy(guest_ram + pg * PAGE_SIZE_16K, snap_ram + pg * PAGE_SIZE_16K, PAGE_SIZE_16K);
                        bits &= bits - 1;
                    }
                }
                if (use_manual_protect) {
                    struct kvm_clear_dirty_log clog = {
                        .slot = 0, .num_pages = NUM_GUEST_PAGES, .first_page = 0, .dirty_bitmap = dirty_bitmap
                    };
                    ioctl(vm_fd, KVM_CLEAR_DIRTY_LOG, &clog);
                }
                vcpu_snapshot_restore(vcpu_fd, &full_snap);
                core_snapshot_restore(vcpu_fd, &core_snap, true);
            }

            if (run_until_ctrl(vcpu_fd, run, inputs[t], NULL, &cval) != 0 || cval != 2) {
                fprintf(stderr, "Timeline %d failed\n", t);
                return 1;
            }
            struct core_snapshot end_cs;
            core_snapshot_save(vcpu_fd, &end_cs);

            ram_hash_no_timer[t] = hash_ram_no_cntvct(guest_ram, GUEST_RAM_SIZE);
            ram_hash_raw[t]      = fnv1a_64(guest_ram, GUEST_RAM_SIZE);
            reg_hash[t]          = hash_core_regs(&end_cs);
            guest_out[t]         = ctrl->out_hash;
            cntvct_start[t]      = ctrl->out_cntvct_0;
            cntvct_delta[t]      = ctrl->out_cntvct_1 - ctrl->out_cntvct_0;

            printf("  %s | RAM(det)=0x%016" PRIx64 " | Regs=0x%016" PRIx64
                   " | CNTVCT_0=%" PRIu64 " (dt=%" PRIu64 " ticks)\n",
                   tl_names[t], ram_hash_no_timer[t], reg_hash[t],
                   cntvct_start[t], cntvct_delta[t]);
        }

        bool pass_replay = (ram_hash_no_timer[0] == ram_hash_no_timer[1]) &&
                           (reg_hash[0] == reg_hash[1]) &&
                           (guest_out[0] == guest_out[1]);
        bool pass_fault  = (ram_hash_no_timer[2] != ram_hash_no_timer[0]) &&
                           (guest_out[2] != guest_out[0]);
        bool pass_iso    = (ram_hash_no_timer[3] == ram_hash_no_timer[0]) &&
                           (reg_hash[3] == reg_hash[0]);
        bool raw_timer_same = (ram_hash_raw[0] == ram_hash_raw[1]);

        printf("\n  Checks:\n");
        printf("    1. Clean replay restore (A == A'):                %s\n", pass_replay ? "PASS (BIT-FOR-BIT IDENTICAL)" : "FAIL");
        printf("    2. Fault-injected divergence (B != A):            %s\n", pass_fault  ? "PASS (DIVERGENT)" : "FAIL");
        printf("    3. Post-fault rollback isolation (A'' == A):      %s\n", pass_iso    ? "PASS (ZERO DIRTY LEAKAGE)" : "FAIL");
        printf("    4. Raw RAM incl. untrapped CNTVCT_EL0 (A == A'):  %s (dt0=%" PRIu64 " vs dt1=%" PRIu64 " ticks @ 24 MHz)\n\n",
               raw_timer_same ? "IDENTICAL" : "DRIFTED (untrapped CNTVCT_EL0!)",
               cntvct_delta[0], cntvct_delta[1]);

        if (!pass_replay || !pass_fault || !pass_iso) {
            return 2;
        }
    }

    /* [8] Experiment 1a: Guest-only hardware PMU determinism under KVM */
    printf("--- [8] Guest-Only PMU Determinism Under KVM (EL1 VBAR + 2x SVC/ERET + unmasked IRQs) ---\n");
    if (p_pmu_type > 0 && e_pmu_type > 0) {
        /* First record perf_event_paranoid & exclude_kernel=0 gating honestly */
        int paranoid = -99;
        FILE *pf = fopen("/proc/sys/kernel/perf_event_paranoid", "r");
        if (pf) { (void)fscanf(pf, "%d", &paranoid); fclose(pf); }
        struct perf_event_attr pa;
        memset(&pa, 0, sizeof(pa));
        pa.size = sizeof(pa); pa.type = (uint32_t)p_pmu_type; pa.config = 0x8d;
        pa.disabled = 1; pa.exclude_host = 1; pa.exclude_kernel = 0;
        int pchk = (int)perf_event_open_sys(&pa, 0, -1, -1, PERF_FLAG_FD_CLOEXEC);
        int pe = (pchk < 0) ? errno : 0;
        if (pchk >= 0) close(pchk);
        printf("  Host perf_event_paranoid=%d -> host perf_event_open(exclude_host=1,exclude_kernel=0): %s (errno=%d: %s)\n",
               paranoid, pchk >= 0 ? "OK" : "BLOCKED", pe, pe ? strerror(pe) : "OK");

        printf("  [8a] Host perf_event_open(exclude_host=1, exclude_kernel=1) on Guest EL0t (VBAR + 2x EL0->EL1->EL0 svc/eret):\n");
        if (run_guest_el0_pmu_det(vcpu_fd, run, ctrl, "P-core(c4)", 4, p_pmu_type, "RAW_0x8d_BRANCH",   0x8d, 100000, 600) != 0)
            fprintf(stderr, "  WARNING: P-core EL0 0x8d check returned non-zero\n");
        if (run_guest_el0_pmu_det(vcpu_fd, run, ctrl, "E-core(c0)", 0, e_pmu_type, "RAW_0x8d_BRANCH",   0x8d,  20000, 600) != 0)
            fprintf(stderr, "  WARNING: E-core EL0 0x8d check returned non-zero\n");
        if (run_guest_el0_pmu_det(vcpu_fd, run, ctrl, "P-core(c4)", 4, p_pmu_type, "RAW_0x8c_INST_ALL", 0x8c,  10000, 600) != 0)
            fprintf(stderr, "  WARNING: P-core EL0 0x8c check returned non-zero\n");

        printf("  [8b] Unprivileged KVM_ARM_VCPU_PMU_V3 + vGICv3 on Guest EL1h (FULL EL1+EL0, VBAR + 2x EL1h svc/eret + unmasked IRQs):\n");
        if (run_guest_el1_pmuv3_det(kvm_fd, vm_type, vcpu_mmap_size, guest_code, guest_len,
                                    "P-core(c4)", 4, p_pmu_type, "PMUv3_0x21_BR_RET", 0x21, 100000, 600) != 0)
            fprintf(stderr, "  WARNING: P-core PMUv3 0x21 check returned non-zero\n");
        if (run_guest_el1_pmuv3_det(kvm_fd, vm_type, vcpu_mmap_size, guest_code, guest_len,
                                    "E-core(c0)", 0, e_pmu_type, "PMUv3_0x21_BR_RET", 0x21,  20000, 600) != 0)
            fprintf(stderr, "  WARNING: E-core PMUv3 0x21 check returned non-zero\n");
        if (run_guest_el1_pmuv3_det(kvm_fd, vm_type, vcpu_mmap_size, guest_code, guest_len,
                                    "P-core(c4)", 4, p_pmu_type, "PMUv3_0x08_INST",   0x08,  10000, 600) != 0)
            fprintf(stderr, "  WARNING: P-core PMUv3 0x08 check returned non-zero\n");
    } else {
        printf("  Apple PMU sysfs types unavailable; skipping guest-only PMU test.\n");
    }
    printf("\n");

    /* [9] Experiment 1b: Guest-only PMI overflow skid under KVM (exclude_host=1, exclude_kernel=1, sample_period=20000 + SIGRTMIN) */
    printf("--- [9] Guest-Only EL0t PMI Skid Under KVM (exclude_host=1, exclude_kernel=1, 0x8d, period=20000, SIGRTMIN) ---\n");
    if (p_pmu_type > 0 && e_pmu_type > 0) {
        run_guest_pmi_skid(vcpu_fd, run, ctrl, "P-core(c4)", 4, p_pmu_type, 20000, 500);
        run_guest_pmi_skid(vcpu_fd, run, ctrl, "E-core(c0)", 0, e_pmu_type, 20000, 500);
        run_guest_pmi_skid(vcpu_fd, run, ctrl, "E-core(c2)", 2, e_pmu_type, 20000, 500);
    }

    free(full_snap.regs);
    munmap(run, (size_t)vcpu_mmap_size);
    close(vcpu_fd);
    close(vm_fd);
    munmap(guest_ram, GUEST_RAM_SIZE);
    munmap(snap_ram, GUEST_RAM_SIZE);
    free(guest_code);
    close(kvm_fd);
    return 0;
}
