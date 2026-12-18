# Plan I execution: Stage A, exact original APK research

Owner authorized execution of the attached Plan I on 2026-12-03. Preserve the complete scope, not merely this stage.

- Build 1018 is the verified combined evidence baseline: 954 unique accepted rows, 562 screen cases, 352 adaptive cases, 40 endurance cases. 472 active and 90 partial/unsupported screen cases. 26 inconclusive candidates, seven without matching endurance. Original archive identities and APK hashes pinned in scripts/plan_i.py.
- Stage A uses the identical measured APK from Build 1015, continued in 1018. No application code, DRM, renderer default, release or distribution changes. Existing workflows remain available; manual Plan I dispatch is isolated from release jobs.
- Complete existing-fixture inventory: 5,488 distinct workload/variant combinations. Historical schema only; not all attached Plan I combinations.
- First priority: TV one feed, SD25 and SD50, OFF/MAP/TOWER/BOTH, every compatible sealed renderer/flag variant with same-style Compose controls. 226 cases in 46 matched groups; plus all seven missing 10-minute candidate/control comparisons (14 cases in seven groups). 240 cases, 53 groups, 366 measured runner-minutes before setup. Twenty concurrent runners maximum; no wall-time guarantee.
- Other stages: priority-phone; activation-gaps; tv/phone-sd25, sd50, hd50, fhd50. missing-endurance is a standalone recovery option, not additional independent evidence after the priority-TV stage.
- Reuse the prior green artifacts. Preserve actual activation, raw logs and per-stage proxy windows; no elimination of renderer candidates in the first screen. Any repeat of a stage must not double-count observations. Require actual test success separately from valid reporting.

## Outstanding beyond this first execution
- Six counterbalanced repeats, sustained comparisons and complete missing fixture and renderer/flag combinations. Existing APK cannot distinguish plain Native from Native+RenderNode, or expose optimized Compose as an independent sealed variant. New APK and independently matched controls required for these paths.
- No-video HUD-only, HD/FHD25 and mixed-quality coverage where supported; independent map/tower motion and revision-correlated visible metrics; actual thermal/power and hardware display validation. Swappy/damage mutually exclusive in current implementation, not a proven combined activation.
- Track cache/static/dynamic separation, dirty visible tower row proof, all 28 original requirement-specific gates and regression evidence remain outstanding. Existing OVERLAY_5S draw-stage windows are not displayed HUD FPS.
- Real TCL and S22 testing unavailable from hosted SwiftShader CI. No architecture promotion, performance guarantee, merge or release. Preserve current behavior and entitlement.
