# A12.5 stage 09 native compiler comparison

Host source `df272b995f87`, Rust 1.91.1, LLVM 21.1.2, x86-64 Linux. The production kernels and shipping compiler settings were held fixed. The probe built four independent configurations and tested each in four balanced orders. PGO used a separate training split. The annotations below are host timing only.

Reproduce with `scripts/plan_a2_native_profile_probe.sh --media` and the generated CMAF and slice fixture directories as `PITWALL_G0_CMAF_DIR` and `PITWALL_G0_SLICE_DIR`.

| Held-out workload | Baseline | Size optimized | PGO | Thin LTO |
|---|---:|---:|---:|---:|
| Encoded CMAF, 25 samples | 409 | 3,560 | 369 | 309 |
| Small CMAF, 2 samples | 35 | 248 | 19 | 15 |
| Encoded slice, 5,542 bytes | 1,907 | 3,641 | 2,970 | 3,184 |
| Encoded slice, 464 bytes | 550 | 794 | 685 | 629 |
| Synthetic slice, 131,765 bytes | 167,139 | 197,486 | 153,228 | 143,232 |

Values are the rounded median of four per-run p95 measurements in nanoseconds. The baseline p95 for encoded CMAF ranged from 318 to 5,374 ns, and the baseline range for the 5,542-byte slice was 1,484 to 13,364 ns. Each arm passed exact output checks, including the scalar comparison against three synthetic and 50 generated encoded slices.

Keep the existing production profile. Thin LTO improved this host's encoded CMAF median but was slower on both sampled encoded slice cases. Neither this probe nor its output checks measure Android JNI time, codec or audio continuity, frame deadlines, or cold-add latency. The stage 09 device comparison requires a matched unchanged baseline, candidate and rollback on the same phone and Android TV.

Fixture SHA-256 digests are retained in the raw workspace benchmark output.
