# All 28 approved requirements — coding checkpoint 12

Date: 2026-12-01. Branch: feature/architecture-g-rust-stitching.
Pre-R4 baseline: e882e4b3fce7b8641eceee9ca75473781dfa3a9b.
This is a source-authoring ledger, NOT a green build, executed test report, measured performance improvement, release decision or device acceptance.

| Workstream | Authored checkpoints | Coding checklist |
|---|---:|---:|
| HUD-01 through HUD-07 | 89/89 | 100% (unchanged) |
| B972-01 through B972-13 | 121/121 | 100% (unchanged) |
| R4-01 through R4-08 | 65/65 | 100% |
| Total | 275/275 | 100% |

R4 closure against PITWALL_B972_R4_CONSOLIDATED_SURFACE_STORAGE_CI_PLAN_2026-12-01.md:

| ID | Previous | Authored | Source evidence |
|---|---:|---:|---|
| R4-01 | 2/7 | 7/7 | Nine version-specific API guard classifications; source inventory includes reflection, native, dependencies, manifest and surface APIs. Preserve API31 and vendor fallbacks. Resolved dependency/API compatibility must be verified by later build/lint/device tests. |
| R4-02 | 7/9 | 9/9 | Full 25/50fps pure/mixed renderer matrix, matched map modes and scopes, per-map controls, six counterbalanced blocks, mandatory parity and interaction evidence. |
| R4-03 | 6/7 | 7/7 | Default-off ADPF, actual worker TID, ownership lifecycle, paired counterbalanced thermal/energy/CPU/video/RAM proof, unsupported and regressed results separate. |
| R4-04 | 5/9 | 9/9 | Actual observed refresh bounds per phase, distinct presentation/defer/repeat/gap signals, optional clear compositor timestamps, strict physical 50/60/120Hz proof entry point. Neither EGL timestamps nor submissions establish physical scanout. |
| R4-05 | 6/8 | 8/8 | Existing actual lifecycle paths, real transient-fence retirement quarantine and bounded recovery, reject competing latch while unresolved, terminal EGL ownership assertions. |
| R4-06 | 6/8 | 8/8 | Matched memory evidence, replay disk attribution, actual bounded checkpoint I/O and 100 seeks, 30-minute same-process repeated panel/video/archive/Cast route soak, sampled active and terminal ownership. No simultaneous competing decoder routes; vendor allocation not invented. |
| R4-07 | 4/8 | 8/8 | Actual minified native entry points, four-ABI ELF/hash/symbol audit, reflective Cast provider, narrow JNI keep, real named layout and settings serialization across signed upgrade. No protected content or credentials in fixtures. |
| R4-08 | 6/9 | 9/9 | Mandatory B972 integration tests, exact gate counts and raw evidence, APK identity, source-bound serial/shard inventory, gate timing and actual job-window timing analysis, 191 screening trial inventory and extended proof-only soak. |
| Total | 43/65 | 65/65 | Authored source checklist only. |

## Committed batches

837c0d96, add994ff, 87e0e51, c1c5ba1, 30a919e, ebfec05, d00bd83, d12217c, 6400a8d, be282bb, c3723ed, de3742e, 1454777 and this final closure commit. Each uses skip-ci. Temporary GitHub write rejection was resolved with smaller commits.

## Compatibility and execution notes

The reviewed application floor remains API31, target API36, compile API37, Java17. No dependency upgrade/removal or broad compatibility-branch deletion was made. The nine guards preserve legitimate TCL, notifications, typed parcelable, audio source, frame timeline and discovery behavior. Public SurfacePackage paths remain conditional; protected output does not participate in clear pixel/compositor proof. Resolved dependency manifests, R8 behavior, native runtime across physical ARM and real device compatibility remain validation, not proven by static inventory.

The full matrix and proof-only 30-minute ownership soak intentionally increase validation coverage and may increase CI elapsed time. Parallel scheduling does not establish a speedup. Actual job-window timing can be calculated from a later successful run's Actions jobs API JSON with scripts/summarize_r4_ci_timing.py. Compare only equivalent exact-source and exact-APK inventories. No CI timing measurement performed.

Physical proof: after installing the matching debug and test APKs on an authorized test device, select a supported refresh mode in settings and use scripts/run_r4_display_proof.sh for each required source/display combination and each paired block. Unsupported refresh modes must remain unavailable, never substituted with fabricated measurements. Real protected playback, phone/TV acceptance, actual GPU/CPU/PSS, thermal, power and visual correctness require subsequent validation.

No compile, test execution, emulator, physical test, benchmark, CI dispatch or release was initiated in this coding continuation. Authored test and implementation code may still require corrections after compilation or execution. No improvement in smoothness, RAM, CI wall time or physical support is claimed. No default renderer promotion is approved.
