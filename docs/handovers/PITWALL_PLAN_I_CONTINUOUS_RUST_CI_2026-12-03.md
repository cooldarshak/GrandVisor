# Plan I continuous Rust-only CI

## Approved scope
Performance research uses 1, 4 and 8 video feeds, plus the no-video HUD-only
fixtures, on both Android 12 phone and constrained TV guests. No Kotlin
stitching performance branch. The production one-source passthrough is
intentional; do not fabricate a Rust stitching workload when no stitch
is needed. All 4/8-source sessions must prove real Rust composition and
native fragment delivery. This is research only; production defaults,
DRM, captions, casting and release policies are unchanged.

## Execution redesign
- A worker installs the exact sealed APKs once and reuses the emulator.
- Warm video screens now run a sequence of up to 24 unique HUD states on
  one attached player and single decoder for each fixed feed geometry,
  rendition and source rate. Scope changes OFF/MAP/TOWER/BOTH and renderer
  changes are explicit. Offline timing data is shared. The old HUD is
  removed, active worker/pinned raster/GPU reservations retire, then the
  new HUD stabilizes before measurement. Feed/geometry switches require
  a new player lifetime; no concurrent decoder or fake toggle proof.
- Raw logs and the actual JUnit footer are sealed once per session.
  State markers, identity, activation, per-phase metrics and shared
  terminal ownership are verified; repeated controls within that exact
  session have the same observation identity, not independent samples.
  Warm/cached playback is not relabelled as live per-window composition;
  cold startup and retirement are not attributed independently to each
  overlay window. Cold, repeats and endurance remain isolated.
- Retain all 7,794 logical case references, all 122 named configurations
  and all 26 historical inconclusive candidates; eliminate 242 redundant
  video-screen observations and consolidate 4,620 video-screen
  instrumentation calls into 242 warm sessions (4,378 actual windows).
  No-video HUD, repeat and endurance retain the earlier protocols.
- Phone and TV priority stages run concurrently. Full repeat and
  endurance stages have independent dependencies after breadth.
- Fresh-source full campaign: approximately 231.8 estimated runner
  hours under configured per-case/session allowances. Actual time can
  differ. At 20 total concurrent workers it cannot fit a 60-minute limit.
  Existing 954 historical results remain distinct evidence.
- Pilot mode: four workers (two devices times two source rates), each
  runs the approved feed counts in sequence, with seven windows per feed
  (OFF, Compose and alternate Map, Tower, BOTH). 84 cases, 12 player
  sessions. Atlas, Native and GLES/Native hybrid representative paths.
  Pilot is not the full architecture comparison or 28-requirement signoff.
  It uses the fresh APK, native/host/critical gates, never publishes.
- Fix Build 1020 failures: update the sole consolidated plan, retain
  coordinated change policy and align workflow and JUnit inventory
  regression tests with the new proof-only jobs. 329 host tests pass
  on complete byte-verified source plus this patch. Android compile,
  real instrumentation and physical device performance remain unverified.
- Remaining constraints: actual GPU/thermal/scanout and entitled DRM
  require devices, and full campaign cannot meet one hour without more
  compute or selective evidence reuse/qualification. No claim of
  final renderer superiority, release readiness or full Plan I completion.


## Superseding duration revision
Use 1x only for all new Plan I campaign cases, including HUD-only.
Screen/repeat: 10 seconds. Stress: 120 seconds, 20 seeks. Old 10-minute
and dual-speed results remain intact. 108-case proof pilot, six workers.
Keep the full 7,794 logical cases and 122 configurations; pack to 178
planned campaign worker launches, with estimated runner hours 87.1.
Build 1021 failed Android test Kotlin compilation (missing opening
quote in overlay result logging); correct it before new dispatch.
No physical acceptance, long-duration qualification or full Plan I
completion claimed.
