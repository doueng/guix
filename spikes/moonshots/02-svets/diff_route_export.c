/*
 * SVETS Prototype A — Experiment 2: Differential Test Against Real Production
 * desktop/build/j313-sched/src/route_export.c.
 *
 * Linked directly against GCC-compiled route_export.c (j313x_enqueue_dsq and
 * j313x_cpuperf_scaled). Supports:
 *   1. File mode:   diff_route_export <select_cpu_oracle.tsv>
 *      Verifies every j313_enqueue_dsq and j313_cpuperf_scaled row produced by
 *      malm.interp against production C.
 *   2. Stream mode: diff_route_export --stream
 *      Reads tab-separated `fname\targs\tgot` vectors from stdin (fed from the
 *      actual emitted select_cpu.bpf.o executed on the RFC 9669 BPF VM across
 *      all caps 1..255 + asymmetric e_cap != p_cap) and compares against real C.
 *
 * Exits non-zero on ANY mismatch.
 */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "j313_route.h"

extern __u32 j313x_enqueue_dsq(__u32 cls);
extern __u32 j313x_cpuperf_scaled(__u32 is_p, __u32 cls, __u32 e_cap,
                                  __u32 p_cap, __u32 util);

static int check_stream(FILE *f, const char *label) {
    char line[256];
    long dsq_tot = 0, dsq_mis = 0;
    long cp_tot = 0, cp_mis = 0;
    long sub256_tot = 0, asym_tot = 0;

    while (fgets(line, sizeof(line), f)) {
        char fname[64], args[128];
        long got_val = 0;
        if (sscanf(line, "%63[^\t]\t%127[^\t]\t%ld", fname, args, &got_val) != 3)
            continue;
        if (strcmp(fname, "j313_enqueue_dsq") == 0) {
            unsigned cls = 0;
            if (sscanf(args, "%u", &cls) != 1) continue;
            unsigned prod = j313x_enqueue_dsq(cls);
            dsq_tot++;
            if (prod != (unsigned)got_val) {
                dsq_mis++;
                if (dsq_mis <= 10)
                    printf("  MISMATCH j313_enqueue_dsq(%u): prod=%u vs model=%ld\n",
                           cls, prod, got_val);
            }
        } else if (strcmp(fname, "j313_cpuperf_scaled") == 0) {
            unsigned is_p = 0, cls = 0, e_cap = 0, p_cap = 0, util = 0;
            if (sscanf(args, "%u,%u,%u,%u,%u", &is_p, &cls, &e_cap, &p_cap, &util) != 5)
                continue;
            unsigned prod = j313x_cpuperf_scaled(is_p, cls, e_cap, p_cap, util);
            cp_tot++;
            if ((e_cap > 0 && e_cap < 256) || (p_cap > 0 && p_cap < 256))
                sub256_tot++;
            if (e_cap != p_cap)
                asym_tot++;
            if (prod != (unsigned)got_val) {
                cp_mis++;
                if (cp_mis <= 10)
                    printf("  MISMATCH j313_cpuperf_scaled(%u,%u,%u,%u,%u): prod=%u vs model=%ld\n",
                           is_p, cls, e_cap, p_cap, util, prod, got_val);
            }
        }
    }

    printf("  [%s] prod route_export.c vs SVETS: enqueue_dsq=%ld/%ld (mis=%ld), "
           "cpuperf_scaled=%ld/%ld (mis=%ld; sub256_cap=%ld, asym_ecap_pcap=%ld)\n",
           label, dsq_tot - dsq_mis, dsq_tot, dsq_mis,
           cp_tot - cp_mis, cp_tot, cp_mis, sub256_tot, asym_tot);
    return (dsq_mis == 0 && cp_mis == 0) ? 0 : 1;
}

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "usage: %s <oracle.tsv | --stream>\n", argv[0]);
        return 2;
    }
    if (strcmp(argv[1], "--stream") == 0) {
        return check_stream(stdin, "BPF-VM-vs-ProdC-FullSweep");
    }
    FILE *f = fopen(argv[1], "r");
    if (!f) {
        perror("fopen");
        return 2;
    }
    int rc = check_stream(f, "Oracle-vs-ProdC");
    fclose(f);
    return rc;
}
