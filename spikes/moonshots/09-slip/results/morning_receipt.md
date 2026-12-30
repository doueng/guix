# SLIP Prototype B — Pre-Generated Ablation Sweep Receipt

- **Search Mode:** Pre-generated 22-candidate ablation sweep (hand-authored gene matrix; NOT autonomous MAP-Elites evolution)
- **Target Kernel:** `projects/malm/lib/alg/fuzzy_core.malm` (pre-`oxzwoknn` baseline; note `fuzzy_core.malm` has 0 production callers — `skal` uses `lib/ds/fuzzy.zig`)
- **Top Hand-Authored Combo:** `g3_elite_lut128` — Hand-Authored Combo (LUT128): range_or + lut128 + branchless_bonus + hoisted loops
- **Hardware:** Apple M1 Air (J313), Pinned Firestorm P-Core **CPU 4**, PMU type `11`, `-O ReleaseFast`, 30 in-process trials/workload (see `results/calibration_summary.json` for `-O ReleaseSafe` + `noinline` + 2,935 real paths + 10-layout A/A calibration!)
- **Gödel Gate Scope:** **`BOUNDED-ONLY`** (`unconditional=False`, `unbounded_loop_proof=False`; per-fn: `{'ascii-lower': 'universal', 'ascii-class': 'universal', 'boundary-bonus': 'universal', 'is-subseq-ci': 'bounded-slice-8', 'score-subseq-ci': 'bounded-slice-4'}`; Z3 equiv `2786.0 ms`, rlimit `6953299`, `malm verify` `208.3 ms`, runtime checksum verified: `True`)
- **Broken Mutants Blocked Pre-Compile:** `6/6`

## Hardware PMU Deltas (`ReleaseFast`, Fixed 64x16 Corpus; Negative Δ = Fewer / Better)

| Workload | Base Cyc/op | Opt Cyc/op | Cycle Reduction | Speedup | Insns Δ | Branch Miss Δ | Wall ns Δ | MW approx $p$ | Cliff's $\delta$ |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `score_subseq_ci` | 116.89 | 91.99 | **+21.30%** | 1.27x | -24.78% | +28.72% | -26.06% | `1.51e-11` | `+1.000` |
| `is_subseq_ci` | 333.15 | 89.69 | **+73.08%** | 3.71x | -32.88% | +74.33% | -75.65% | `1.51e-11` | `+1.000` |
| `ascii_class` | 2.68 | 1.02 | **+62.05%** | 2.63x | -61.08% | -94.54% | -62.66% | `1.51e-11` | `+1.000` |
| `boundary_bonus` | 2.90 | 2.80 | **+3.14%** | 1.03x | -3.24% | +387.68% | -12.28% | `1.51e-11` | `+1.000` |

## Mutants Rejected by Gödel Gate (Never Compiled)

| Candidate | Failed Function | Failure Kind | Z3 Time | Concrete Counterexample |
|---|---|---|---:|---|
| `g1_lower_bug_obo` | `ascii-lower` | `value-mismatch` | 7.0 ms | `{'c': 90}` |
| `g1_lower_bug_trap` | `ascii-lower` | `new-trap` | 6.7 ms | `{'c': 19}` |
| `g1_class_bug_cr` | `ascii-class` | `value-mismatch` | 7.8 ms | `{'c': 13}` |
| `g1_bonus_bug_prec` | `boundary-bonus` | `value-mismatch` | 7.9 ms | `{'prev-cls': 0, 'cur-cls': 4}` |
| `g1_bonus_bug_oob` | `boundary-bonus` | `new-trap` | 28.6 ms | `{'prev-cls': 88, 'cur-cls': 250}` |
| `g2_score_bug_gap` | `score-subseq-ci` | `value-mismatch` | 861.6 ms | `{'needle': [96, 64], 'hay': [9, 96, 192, 64]}` |

## Post-Hoc 2D Grid Projection (ELF Footprint x Branch Density — Not Used for Parent Selection)

| Niche Cell | Best Candidate | Code+ROData Bytes | `score_subseq_ci` Cyc Red | `ascii_class` Cyc Red |
|---|---|---:|---:|---:|
| `compact / branchy` | `g2_subseq_hoist_early` | 1036 B | -0.97% | +2.52% |
| `compact / low_branch` | `g2_score_hoist_early` | 1060 B | +20.39% | +3.99% |
| `large_bloat / low_branch` | `g3_elite_lut256` | 1236 B | -7.10% | +62.20% |
| `medium / branchy` | `g1_bonus_lut25` | 1220 B | +0.71% | +1.64% |
| `medium / low_branch` | `g3_elite_lut128` | 1100 B | +21.30% | +62.05% |
| `medium / mid_branch` | `g1_class_lut256` | 1092 B | +1.90% | +62.19% |
