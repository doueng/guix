#define _GNU_SOURCE
#include <asm/kvm.h>
#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <linux/kvm.h>
#include <math.h>
#include <sched.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

/*
 * KÖL (Keel) Hardest-Unknown Stress Test #2:
 * Real Apple M1 /dev/kvm AArch64 Micro-Hypervisor & 16 KB CoW Multiverse Fork/Rollback
 *
 * Probes & Benchmarks:
 *  1. KVM capabilities on Apple M1 Linux 7.3.7-asahi (IPA size, dirty log ring,
 *     manual dirty log protect2, ARM PMUv3, PTRAUTH, PSCI 0.2, 16 KB host pages).
 *  2. KVM_ARM_VCPU_PMU_V3 probe: tests feature bit + KVM_ARM_VCPU_PMU_V3_CTRL ioctls
 *     and reports exact return code / errno on Apple Silicon.
 *  3. VM + vCPU creation latency (20 iterations).
 *  4. MMIO VM-exit round-trip latency (10,000 exits) & in-kernel HVC SMCCC_VERSION latency.
 *  5. Full vCPU register inventory (KVM_GET_REG_LIST) + save/restore cost.
 *  6. Multiverse Snapshot + Dirty-Page Rollback latency across D = 1, 10, 100, 1000
 *     dirty 16 KB pages (measuring dirty-log fetch, selective page restore, dirty-log
 *     re-arm, and vCPU register restore — both standard & MANUAL_DIRTY_LOG_PROTECT2!).
 *  7. Exact Determinism & Cross-Timeline Isolation Check:
 *     - Snapshot S0 -> Timeline A -> Rollback -> Timeline A' (must be bit-for-bit identical!)
 *     - Rollback -> Timeline B (fault injected via MMIO) -> divergent RAM digest
 *     - Rollback -> Timeline A'' -> bit-for-bit identical to Timeline A (zero leakage!)
 *     - Also reports CNTVCT_EL0 drift vs virtual timer register restore!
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

/* ARM64 core register IDs for KVM_GET_ONE_REG / KVM_SET_ONE_REG */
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
};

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

static void pin_to_pcore(int cpu) {
    cpu_set_t set;
    CPU_ZERO(&set);
    CPU_SET(cpu, &set);
    (void)sched_setaffinity(0, sizeof(set), &set);
    sched_yield();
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

/* Hash guest RAM excluding the 16-byte CNTVCT telemetry fields at CTRL_OFF+0x28..0x37,
 * plus also compute full raw RAM hash including CNTVCT! */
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

static int set_reg64(int vcpu_fd, uint64_t id, uint64_t val) {
    struct kvm_one_reg reg = { .id = id, .addr = (uint64_t)(uintptr_t)&val };
    return ioctl(vcpu_fd, KVM_SET_ONE_REG, &reg);
}

static int get_reg64(int vcpu_fd, uint64_t id, uint64_t *val) {
    struct kvm_one_reg reg = { .id = id, .addr = (uint64_t)(uintptr_t)val };
    return ioctl(vcpu_fd, KVM_GET_ONE_REG, &reg);
}

/* Dynamic vCPU full register snapshot (supports 32/64/128-bit regs from KVM_GET_REG_LIST) */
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
    return 1ULL << sz_code; /* 0->1, 1->2, 2->4, 3->8, 4->16 */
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
            /* Probe whether writable (some ID_* feature regs are read-only or invariant) */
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

/* Fast architectural core-only snapshot (X0..X30, SP, PC, PSTATE, SP_EL1, ELR_EL1, SPSR_EL1) */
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

static void probe_pmu_v3(int kvm_fd, unsigned long vm_type) {
    printf("--- [2] KVM_ARM_VCPU_PMU_V3 Hardware Probe (vm_type=IPA %lu-bit) ---\n", vm_type);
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

        uint32_t pmu_id = 11;
        struct kvm_device_attr attr_pmu = {
            .group = KVM_ARM_VCPU_PMU_V3_CTRL,
            .attr  = KVM_ARM_VCPU_PMU_V3_SET_PMU,
            .addr  = (uint64_t)(uintptr_t)&pmu_id
        };
        int set_pmu = ioctl(vcpu_fd, KVM_SET_DEVICE_ATTR, &attr_pmu);
        printf("  KVM_SET_DEVICE_ATTR(PMU_V3_SET_PMU=11/firestorm): rc=%d errno=%d (%s)\n",
               set_pmu, set_pmu < 0 ? errno : 0, set_pmu < 0 ? strerror(errno) : "OK");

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

    /* Fresh VM #2: create vGICv3 BEFORE PMU_V3_IRQ & PMU_V3_INIT! */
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

            uint32_t pmu_id = 11;
            struct kvm_device_attr a_pmu = {
                .flags = 0,
                .group = KVM_ARM_VCPU_PMU_V3_CTRL,
                .attr  = KVM_ARM_VCPU_PMU_V3_SET_PMU,
                .addr  = (uint64_t)(uintptr_t)&pmu_id
            };
            uint32_t irq = 23;
            struct kvm_device_attr a_irq = {
                .flags = 0,
                .group = KVM_ARM_VCPU_PMU_V3_CTRL,
                .attr  = KVM_ARM_VCPU_PMU_V3_IRQ,
                .addr  = (uint64_t)(uintptr_t)&irq
            };
            struct kvm_device_attr a_init = {
                .flags = 0,
                .group = KVM_ARM_VCPU_PMU_V3_CTRL,
                .attr  = KVM_ARM_VCPU_PMU_V3_INIT,
                .addr  = 0
            };
            int r1 = ioctl(vc2, KVM_SET_DEVICE_ATTR, &a_pmu);
            int e1 = (r1 < 0) ? errno : 0;
            int r2 = ioctl(vc2, KVM_SET_DEVICE_ATTR, &a_irq);
            int e2 = (r2 < 0) ? errno : 0;
            int r3 = ioctl(vc2, KVM_SET_DEVICE_ATTR, &a_init);
            int e3 = (r3 < 0) ? errno : 0;
            printf("  [Fresh VM w/ vGICv3 init=%d] SET_PMU(11)=%d (errno=%d) | SET_IRQ(PPI 23)=%d (errno=%d) | INIT=%d (errno=%d)\n",
                   gi, r1, e1, r2, e2, r3, e3);
            close((int)gic_dev.fd);
        }
        close(vc2);
        close(vm2);
    }
    printf("\n");
}

static void bench_vm_create(int kvm_fd, unsigned long vm_type, size_t guest_code_len, const uint8_t *guest_code) {
    printf("--- [3] VM + vCPU Creation Latency (20 iterations, 16 MiB 16 KB-aligned RAM) ---\n");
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
        ioctl(vm_fd, KVM_SET_USER_MEMORY_REGION, &mem);
        int vcpu_fd = ioctl(vm_fd, KVM_CREATE_VCPU, 0);
        struct kvm_vcpu_init init;
        memset(&init, 0, sizeof(init));
        ioctl(vm_fd, KVM_ARM_PREFERRED_TARGET, &init);
        ioctl(vm_fd, KVM_ARM_VCPU_INIT, &init);
        void *run = mmap(NULL, (size_t)vcpu_mmap_size, PROT_READ | PROT_WRITE, MAP_SHARED, vcpu_fd, 0);
        uint64_t t1 = now_ns();

        times[i] = t1 - t0;
        if (run != MAP_FAILED) munmap(run, (size_t)vcpu_mmap_size);
        close(vcpu_fd);
        close(vm_fd);
        munmap(ram, GUEST_RAM_SIZE);
    }

    qsort(times, 20, sizeof(uint64_t), cmp_u64);
    printf("  VM+vCPU create+init: min=%.1f us | median=%.1f us | p95=%.1f us | max=%.1f us\n\n",
           (double)times[0] / 1e3, (double)times[10] / 1e3,
           (double)times[19 - 1] / 1e3, (double)times[19] / 1e3);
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

int main(int argc, char **argv) {
    const char *guest_path = (argc > 1) ? argv[1] : "guest.bin";

    printf("================================================================================\n");
    printf("KÖL Stress Test #2: Real Apple M1 /dev/kvm Bare-Metal Multiverse Hypervisor\n");
    printf("================================================================================\n");

    pin_to_pcore(4);

    /* Load bare-metal AArch64 guest binary */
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
    printf("  Guest binary loaded:             %s (%zu bytes)\n\n", guest_path, guest_len);

    /* Probe PMUv3 */
    probe_pmu_v3(kvm_fd, vm_type);

    /* Benchmark VM + vCPU creation */
    bench_vm_create(kvm_fd, vm_type, guest_len, guest_code);

    /* Create main multiverse VM */
    int vm_fd = ioctl(kvm_fd, KVM_CREATE_VM, vm_type);
    if (vm_fd < 0) { perror("KVM_CREATE_VM"); return 1; }

    /* Enable MANUAL_DIRTY_LOG_PROTECT2 if supported so we can clear individual dirty pages! */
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
        printf("  HVC #0 SMCCC_VERSION (%" PRIu64 " calls):  %.1f ns/call (in-EL2 KVM trap, ret=0x%" PRIx64 ")\n\n",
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

    /* Allocate dirty bitmap: 1024 pages -> 128 bytes (16 x u64) */
    uint64_t dirty_bitmap[NUM_GUEST_PAGES / 64];

    /* [6] Multiverse Snapshot + Dirty-Page Rollback Latency across D = 1, 10, 100, 1000 */
    printf("--- [6] Multiverse Dirty-Page Rollback Latency (16 KB pages, manual_protect2=%s) ---\n",
           use_manual_protect ? "ON" : "OFF");
    printf("  %-6s | %-8s | %10s | %10s | %10s | %10s | %10s | %10s\n",
           "DirtyD", "BitmapOn", "GetDirty", "MemRestore", "ClearLog", "CoreRegs", "FullRegs", "Total(Core)");
    printf("  -------+----------+------------+------------+------------+------------+------------+------------\n");

    const uint64_t dirty_counts[] = { 1, 10, 100, 1000 };
    const int N_BENCH = 31;

    for (size_t di = 0; di < sizeof(dirty_counts)/sizeof(dirty_counts[0]); di++) {
        uint64_t D = dirty_counts[di];

        /* Prepare clean VM at Checkpoint S0 */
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

        /* Save Checkpoint S0: full RAM baseline + vCPU registers */
        memcpy(snap_ram, guest_ram, GUEST_RAM_SIZE);
        vcpu_snapshot_save(vcpu_fd, &full_snap);
        core_snapshot_save(vcpu_fd, &core_snap);

        /* Arm dirty page tracking for all pages */
        struct kvm_dirty_log dlog = { .slot = 0, .dirty_bitmap = dirty_bitmap };
        ioctl(vm_fd, KVM_GET_DIRTY_LOG, &dlog);
        if (use_manual_protect) {
            struct kvm_clear_dirty_log clog = {
                .slot = 0,
                .num_pages = NUM_GUEST_PAGES,
                .first_page = 0,
                .dirty_bitmap = dirty_bitmap
            };
            memset(dirty_bitmap, 0xff, sizeof(dirty_bitmap));
            ioctl(vm_fd, KVM_CLEAR_DIRTY_LOG, &clog);
        }

        uint64_t t_get[31], t_mem[31], t_clr[31], t_creg[31], t_freg[31];
        uint64_t last_pop = 0;

        for (int iter = 0; iter < N_BENCH; iter++) {
            /* Run guest from S0 -> dirties D data pages + page 0 telemetry */
            if (run_until_ctrl(vcpu_fd, run, 0xCAFEBABE12345678ULL, NULL, &cval) != 0 || cval != 2) {
                fprintf(stderr, "Branch run failed\n");
                return 1;
            }

            /* 1. Fetch dirty bitmap */
            memset(dirty_bitmap, 0, sizeof(dirty_bitmap));
            uint64_t t0 = now_ns();
            if (ioctl(vm_fd, KVM_GET_DIRTY_LOG, &dlog) < 0) { perror("KVM_GET_DIRTY_LOG"); return 1; }
            uint64_t t1 = now_ns();

            /* 2. Selectively restore ONLY dirty 16 KB pages */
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

            /* 3. Re-arm write-protect on dirty pages only */
            if (use_manual_protect) {
                struct kvm_clear_dirty_log clog = {
                    .slot = 0,
                    .num_pages = NUM_GUEST_PAGES,
                    .first_page = 0,
                    .dirty_bitmap = dirty_bitmap
                };
                if (ioctl(vm_fd, KVM_CLEAR_DIRTY_LOG, &clog) < 0) {
                    perror("KVM_CLEAR_DIRTY_LOG");
                    return 1;
                }
            }
            uint64_t t3 = now_ns();

            /* 4a. Restore full register set (measured separately), then core restore */
            vcpu_snapshot_restore(vcpu_fd, &full_snap);
            uint64_t t4 = now_ns();
            core_snapshot_restore(vcpu_fd, &core_snap, true);
            uint64_t t5 = now_ns();

            t_get[iter]  = t1 - t0;
            t_mem[iter]  = t2 - t1;
            t_clr[iter]  = t3 - t2;
            t_freg[iter] = t4 - t3;
            t_creg[iter] = t5 - t4;
            last_pop = pop;
        }

        qsort(t_get,  N_BENCH, sizeof(uint64_t), cmp_u64);
        qsort(t_mem,  N_BENCH, sizeof(uint64_t), cmp_u64);
        qsort(t_clr,  N_BENCH, sizeof(uint64_t), cmp_u64);
        qsort(t_creg, N_BENCH, sizeof(uint64_t), cmp_u64);
        qsort(t_freg, N_BENCH, sizeof(uint64_t), cmp_u64);

        double med_get  = (double)t_get[N_BENCH / 2]  / 1e3;
        double med_mem  = (double)t_mem[N_BENCH / 2]  / 1e3;
        double med_clr  = (double)t_clr[N_BENCH / 2]  / 1e3;
        double med_creg = (double)t_creg[N_BENCH / 2] / 1e3;
        double med_freg = (double)t_freg[N_BENCH / 2] / 1e3;
        double tot_core = med_get + med_mem + med_clr + med_creg;

        printf("  %-6" PRIu64 " | %4" PRIu64 "/1024 | %7.2f us | %7.2f us | %7.2f us | %7.2f us | %7.2f us | %7.2f us\n",
               D, last_pop, med_get, med_mem, med_clr, med_creg, med_freg, tot_core);
    }
    printf("  (Note: BitmapOn = D data pages + 1 control/telemetry page 0 = D+1 dirty 16 KB pages)\n\n");

    /* [7] Exact Determinism, CNTVCT_EL0 Virtual Time & Cross-Timeline Fault Isolation */
    printf("--- [7] Multiverse Determinism & Fault-Injection Isolation Verification ---\n");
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

        /* Capture S0 */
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

        /* Helper lambda-like sequence for 4 runs: A, A', B(fault), A'' */
        const char *tl_names[4] = {
            "Timeline A   (clean #1)    ",
            "Timeline A'  (clean replay)",
            "Timeline B   (FAULT inject)",
            "Timeline A'' (post-fault)  "
        };
        const uint64_t inputs[4] = {
            0xCAFEBABE12345678ULL,
            0xCAFEBABE12345678ULL,
            0xDEADBEEF0000BAD1ULL, /* injected device fault! */
            0xCAFEBABE12345678ULL
        };
        uint64_t ram_hash_no_timer[4];
        uint64_t ram_hash_raw[4];
        uint64_t reg_hash[4];
        uint64_t guest_out[4];
        uint64_t cntvct_start[4], cntvct_delta[4];

        for (int t = 0; t < 4; t++) {
            if (t > 0) {
                /* Rollback to S0 via dirty bitmap + full vCPU restore */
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
        printf("    1. Clean replay determinism (A == A'):            %s\n", pass_replay ? "PASS (BIT-FOR-BIT IDENTICAL)" : "FAIL");
        printf("    2. Fault-injected divergence (B != A):            %s\n", pass_fault  ? "PASS (DIVERGENT)" : "FAIL");
        printf("    3. Post-fault rollback isolation (A'' == A):      %s\n", pass_iso    ? "PASS (ZERO DIRTY LEAKAGE)" : "FAIL");
        printf("    4. Raw RAM incl. untrapped CNTVCT_EL0 (A == A'):  %s (dt0=%" PRIu64 " vs dt1=%" PRIu64 " ticks @ 24 MHz)\n",
               raw_timer_same ? "IDENTICAL" : "DRIFTED (expected without EL2 CNTVCT trap!)",
               cntvct_delta[0], cntvct_delta[1]);

        if (!pass_replay || !pass_fault || !pass_iso) {
            return 2;
        }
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
