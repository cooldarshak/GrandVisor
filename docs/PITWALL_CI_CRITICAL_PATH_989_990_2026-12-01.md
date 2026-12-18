# CI critical-path correction after Builds 989/990

Source baseline: 0f9a81462cf7051aefb4610a3e8e8cb70b16fac3. No app production code, renderer defaults, decoder/casting/login/DRM features or test durations changed. No intermediate build dispatched (existing HUD dispatch hold).

## Evidence

GitHub run 989 (prior repository actions/runs/46574101362): created-to-updated 59.85 min, APK build 14.47 min, assembly 5.88 min, JVM 3.45 min, G0 native/ABI 2.85 min. Both API31 jobs cancelled after ~45 min. API36 passed.

Run 990 (prior repository actions/runs/46581072211): created-to-updated 58.20 min, APK build 12.82 min (assembly 5.23, JVM 3.02, G0 native/ABI 2.55). Equivalence duplicated serial full and parallel jobs. Successful phone31/tv31-lowram jobs: smoke25 9.17/8.98 min, long50 13.25/13.22 min, history-cadence 14.75/14.23 min. API36 3.77 min. Both integration jobs cancelled after 45 min.

Exact logs phone (prior repository actions/runs/46581072211/job/142420753556), TV (prior repository actions/runs/46581072211/job/142420753544): all eleven debug integration invocations completed including TLS, before minified instrumentation. Last service-ready log 05:27:45 UTC phone / 05:27:20 UTC TV; cancellation 06:08:56 UTC. Downloaded both partial artifacts, debug ledgers complete, minified runtime reports empty. Stalled minified am instrument invocation, not confirmed cause of startup/JNI hang. No runtime success claim for either run.

## Changes

Default complete parallel layout for proof and distributable Architecture G runs; full serial and explicit proof-only equivalence remain selectable. Seven independent shards per API31 device (integration, smoke25, long50, history-cadence, HUD map, HUD tower, coordinated and complete panels), plus separate minified gate on each API31 proof device. API36 unchanged. 15 parallel jobs for normal builds; 17 proof-only; 19 equivalence including full serial controls. Max parallel 17, subject to GitHub runner availability. All paired candidate cases for each panel remain on same guest; exact-source encrypted bundle and signed upgrade checks retained. No test execution result cache, skipped mandatory test, reduced 30s phase, reduced 30min endurance, or changed TV emulator constraints. Full expected gate and trial inventories verified on all layouts, missing shard/duplicate/wrong bundle remains fatal. 85 trials per API31 profile, 170 total. Existing deep proof still explicit, same thermal/seek/repeat lengths, now consumes new HUD shards. No publishing on failure.

Fix build configuration drift: set minified proof environment for entire build job, install/enable proof Swappy before first Gradle task. Reuse Gradle daemon through dependency graphs and stop afterward. Keep --no-build-cache for test/assembly, all prior validation, fixtures, reports, APK outputs, and native proofs.

Run hung minified case independently, preserve actual non-debuggable APK upgrade, JNI floor assertions and marker; force stop target/test before and after replacement. Bound instrumentation invocation (180 seconds minified; 300 seconds other integration; 1200 seconds overlay class, comfortably above its unchanged test phases). Timeout is hard failure, not retry or pass even if stray OK footer; collect activity instrumentation state, process list, bounded recent logcat, retain timed-out gate artifacts and elapsed TSV. Distinguish entry/load/floor stages in test. Initial boot still requires three stable probes; later invocations check both services immediately and repeat full guard on failure. Minified startup cause remains unconfirmed; new Android execution required.

Target normal complete screening wall time ~30–35 min based on measured 12.82 min build + longest prior successful parallel shard 14.75 min + runner/setup/report margin; new HUD cases, CMake, queue and runtime can shift this estimate. No measured post-change duration or Android runtime equivalence yet. Deep proof necessarily takes longer than screening because its mandatory sustained runs are not shortened. Physical-device evidence still separate. This is CI optimisation only, not a declaration of full B972/R4 or HUD completion.
