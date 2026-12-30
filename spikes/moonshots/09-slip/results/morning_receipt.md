# SLIP Morning Proof & Speedup Receipt

- **Target Kernel:** `projects/malm/lib/alg/fuzzy_core.malm`
- **Champion Candidate:** `g3_elite_compact` — Crossover (Compact): range_or + bitmask + branchless_bonus + hoisted early-exit loops
- **Hardware:** Apple M1 Air (J313), Pinned Firestorm P-Core **CPU 4**, `apple_firestorm_pmu` (type 11), 30 trials/workload
- **Gödel Gate:** **PROVED** (Z3 equiv: `1114.6 ms`, rlimit `6935658`, `malm verify`: `94.2 ms`, runtime checksum: **100% bit-exact**)
- **Broken Mutants Blocked Pre-Compile:** `6/6` (100% caught by Z3 with concrete counterexamples)

## Champion Hardware PMU Results (30 Trials, Mann-Whitney U Gate $p < 0.001$)

| Workload | Base Cyc/op | Opt Cyc/op | Cycle Speedup | Insns Δ | Branch Miss Δ | Wall ns Δ | Mann-Whitney $p$ | Cliff's $\delta$ |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| `score_subseq_ci` | 121.31 | 97.62 | **+19.53%** | +23.75% | -15.72% | +61.56% | `1.51e-11` | `+1.000` |
| `is_subseq_ci` | 333.87 | 90.93 | **+72.77%** | +32.88% | -82.24% | +87.05% | `1.51e-11` | `+1.000` |
| `ascii_class` | 2.61 | 2.40 | **+7.99%** | +26.22% | +68.79% | +39.60% | `1.50e-11` | `+1.000` |
| `boundary_bonus` | 2.91 | 2.82 | **+3.19%** | +3.24% | -173.61% | +57.44% | `1.51e-11` | `+1.000` |

## Mutants Rejected by Gödel Gate (Never Compiled)

| Candidate | Failed Function | Failure Kind | Z3 Time | Concrete Counterexample |
|---|---|---|---:|---|
| `g1_lower_bug_obo` | `ascii-lower` | `value-mismatch` | 11.9 ms | `{'c': 90}` |
| `g1_lower_bug_trap` | `ascii-lower` | `new-trap` | 7.6 ms | `{'c': 19}` |
| `g1_class_bug_cr` | `ascii-class` | `value-mismatch` | 20.9 ms | `{'c': 13}` |
| `g1_bonus_bug_prec` | `boundary-bonus` | `value-mismatch` | 5.6 ms | `{'prev-cls': 0, 'cur-cls': 4}` |
| `g1_bonus_bug_oob` | `boundary-bonus` | `new-trap` | 19.4 ms | `{'prev-cls': 88, 'cur-cls': 250}` |
| `g2_score_bug_gap` | `score-subseq-ci` | `value-mismatch` | 449.8 ms | `{'needle': [96, 64], 'hay': [9, 96, 192, 64]}` |

## MAP-Elites Archive (2D Footprint × Branch Density)

| Niche Cell | Elite ID | Code+ROData Bytes | `score_subseq_ci` Speedup | `ascii_class` Speedup |
|---|---|---:|---:|---:|
| `compact / branchy` | `g2_subseq_hoist_early` | 1036 B | -0.66% | +1.12% |
| `compact / low_branch` | `g2_score_hoist_early` | 1060 B | +18.74% | +0.80% |
| `large_bloat / branchy` | `g1_bonus_lut25` | 1336 B | -3.30% | -0.58% |
| `large_bloat / low_branch` | `g3_elite_lut128` | 1352 B | +9.98% | -402.84% |
| `large_bloat / mid_branch` | `g1_class_lut256` | 1312 B | -14.54% | -639.03% |
| `medium / branchy` | `g1_lower_branchless` | 1064 B | -30.69% | -4.20% |
| `medium / low_branch` | `g3_elite_compact` | 1160 B | +19.53% | +7.99% |
