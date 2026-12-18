# Build 1001 runtime audit and correction batch

Source c7357f0bdb3289a7c485c216d70475b0dd48e0df. Run 46789929037: 54 jobs, 39 passed, 12 failed (11 instrumentation + final publication), 3 skipped. APK, native byte parity, M66/M75 passed. JVM: 1333 total, one skipped, zero failures/errors; host 251 passed.

| Failure | Correction / limitation |
|---|---|
| Four raw map shards, second candidate | Parent-window FrameMetrics are not independent raw-plane frame metrics. Require >=10 successful raw swaps and exact presented full-plane counts; retain phase video and pixel gates. |
| API31 route/HUD map target | Interactive fixture inset 60px, larger panel and matching tower touch coordinates, frame-commit synchronization. Public SurfacePackage attach before first frame; fallback not suppressed until commit/swap. API34 child visibility unchanged. |
| Cast reconnect | Revoke old coroutine slots before cancellation, preventing inline finally from stopping retained service. |
| Offline archive | Nonsecret fixture tokens only; no production entitlement changes. |
| HEVC capability | Explicit clear software emulator branch on identified emulator only, complete same frame/decoder/surface assertions; hardware proof NOT_TESTED. Hardware remains required by default on physical devices and normal build. |
| Minified runner timeout | Dedicated platform runner for same assertions without AndroidJUnitRunner discovery; retain hard timeout and actual completion marker, better diagnostics. Hypothesis not yet proven. |
| ImageReader damage reference blank | Fence the test-only GLES producer before actual queue swap; exact window-pixel assertions remain. |
| GPU Cast fresh capture timeout | Retain phase-specific readiness error and log evidence; actual cause not established. |
| API36 fine tower pixels | Unresolved, exact channel tolerance retained. |
| PIT blank parity | Frame-commit readiness and surface attachment correction; unresolved until real pixel test passes. |

Preliminary full50 BOTH TRACK 1x/1.5x submissions/s and after PSS: phone Compose 7.0/7.2,200.9 MiB; Native 8.2/8.3,206.4; GLES 7.8/7.5,221.0. TV Compose 7.9/8.5,194.0; Native 12.3/10.9,216.9; GLES 9.9/8.7,231.5. One trial per combination, software emulation and independent runner load; no physical comparison, no graphics memory conclusion, no candidate promotion. All existing thresholds, route cycles, stress duration and final publication gating remain except correct independent plane metric and explicitly scoped emulator clear decoder proof. No physical hardware proof claimed.

The consolidated patch is uncompiled here. Run all existing CI gates before claiming acceptance. Do not weaken fine tower pixel parity, Cast capture timeouts or hardware device requirements to make the run green.
