# A2 native runtime activation — actual routes, not dormant code

## Shipping architecture boundary

The production Android host stays Media3/MediaCodec + Android UI/platform
services. Settings.nativeRustStitching is true and the default decoder mode is
SINGLE. Existing Rust stitching, verified fragment storage and compact timing
paths are production features; the new A2 candidate modes are independent,
transient diagnostic settings, not a quiet change of default. All actual
video authorization, validation, decoder/surface ownership and platform effects
remain with the established owners. An observed native decision is not a
physical moving-frame witness.

| Candidate | Actual wired path | Activation evidence / scope |
|---|---|---|
| Selection shadow | SelectionTransitionCoordinator publishes actual state and observes native commands; ControlSeekBatch and pure control decisions compared | A2_SELECTION_SHADOW/A2_SEEK_SHADOW/A2_CONTROL_SHADOW authority=SHADOW |
| Selection and seek candidate | SelectionTransitionCoordinator.begin/accept/cancel consume matched native scalar results **before** committing local reducer state; ControlSeekBatch consumes matched native returned/pending target; AppState pre-effect quality/audio/speed/decoder/Cast decisions return native decision | same trace, authority=CANDIDATE, verdict=MATCH; any divergence disables candidate and falls back exactly once. Publication of installed picture remains based on real platform proof. |
| Archive metadata lookup candidate | FiniteArchiveMetadataReuse validated playlist/init lookup uses native op5 exact retained IDs, elapsed prune timestamp, auth/network-safe scope comparison and hit/miss; Kotlin owner retains validated bytes, no-store/freshness rules | INDEX_CANDIDATE_HIT / MISS / FALLBACK in actual cache totals. Attach only at an empty index; re-open replay if needed. |
| Archive group lane candidate | ArchiveWorkAdmission foreground and speculative lane in HevcArchiveVodSession consume Rust FIFO admission/poll/claim/cancel/release decisions against exact current safety state | A2_NATIVE_ARCHIVE_LANE verdict=APPLIED, or explicit FALLBACK/UNAVAILABLE. Enabled when a new archive session constructs lanes. Android lock/condition retains deadline and provider ownership. |
| Archive scheduler shadow | Independent actual group admission/retirement model and metadata callable lane observation | A2_MODEL_TRACE exact scalar transcript; no model claims wire deadline for metadata. Replay with --models. |
| Track map pose candidate | TrackMap retained marker scene uses NativeMapPoseCandidate and NativeHotPath.nativeMapPoseFrame for batched pose/projection | MAP_POSE requested=RUST actual=RUST proof=COMMANDS_ONLY; actual=KOTLIN must count as fallback. Ordinary Canvas/detailed quality modes are not qualified by this receipt. |
| Slint dashboard | Separate synthetic experiment only, not in production dependency graph | Declined for current pinned backend due actual Android lifecycle, accessibility, TV keys/font scale and video-host integration gaps. No production resource/latency claim. |

The candidate integrations are actual callable owner paths. Their scalar
decisions are parity-checked against the existing safe state; this initial
candidate is intended to obtain recorded device parity, not yet a claim that
duplicated Kotlin policy has been removed or that JNI improves CPU. Do not
bypass the current demand/provider deadline safety merely for an architectural
label. Only measured and independently verified results justify promoting an
experimental path.

## First phone test / activation check (one candidate at a time)

Enable diagnostic logs under Settings > Diagnostics. Start a recorded replay
with the same manual quality, speed and network as control. Keep the default
experiment switches off for a short control. Then, with each candidate enabled
independently, open a new replay where needed and verify activation fields
above. Use one, four and eight feeds where capable; test 1→4, add/replace,
4→8, seek, 5→1 with map and tower continuously enabled, and normal stop/reopen.
Keep exact layout/quality/route across paired control and candidate. Note
actual correct moving-picture arrival, retained-picture freeze and any fallback;
export the raw diagnostics. Test Track map candidate only when actual retained
map path is in use. A selected switch without activation evidence is not a
successful experiment. Separately qualify mobile and Wi-Fi; do not infer
one network's negotiated transport from the other. Detailed physical campaign
and accepted thresholds remain in the A2 plan and sealed receipt tools.

## Library selection decision

- **Tokio 1.48.0 + Reqwest 0.13.2 + Rustls** already ship in the native
  transport candidate, including HTTP/2 and HTTP/3 capability. Reuse the
  existing bounded buffers, cancellation and connection pooling. Capability
  does not prove actual CDN ALPN; retain the transport benchmark and evidence.
- **Cargo, cargo-ndk, Gradle** are the actual locked multi-ABI build chain.
  Native dependencies are reused by exact identity; app APKs must be rebuilt
  when production source changes.
- **Serde / tracing** are already in Cargo.lock as transitive dependencies.
  Use them directly only for measured serialization or logging needs. The
  existing hot paths use compact typed buffers and bounded redacted log
  receipts, not JSON per frame. No new dependency for a label alone.
- **SQLite/rusqlite** may be valuable for a measured high-cardinality durable
  index, but current replay playback uses bounded in-memory cache, immutable
  media leases and platform preferences. Do not introduce a disk round trip,
  second persistence authority or duplicate SQLite library to the segment
  hot path without an identified bottleneck, migration/rollback and data
  retention proof.
- **Slint** is isolated, not shipped. Pinned Android implementation has
  demonstrated integration blockers; the existing platform UI remains.

## Qualification build input preflight

The real successful Build 1174 (run 48487756770) has distinct source identities:
original production app f8399bd0347de370d91f711028a837a3f558171b
(Build 1170), harness/workflow e8207c5a673bdccf8219de292fc0f505802e784f.
Its independent reuse proof binds both staged APK digests. Local preflight
checked the exact downloaded APK digest against the release seal, the actual
Swappy manifest source against the original app source, all eight packaged
Swappy/shared runtime library fingerprints/ELF identities, and unchanged
fixture/native Swappy recipes. The sole Gradle exception is the exact
reviewed Robolectric API 33/34/36 test-runtime filter edit; arbitrary Gradle
changes still reject input reuse. The encrypted fixture stage is CI-owned.
Build 1170 itself failed its full workflow, so it is *not* used as the
successful regression baseline; Build 1174 is.

A focused signed phone candidate must compile the current APK and current
four native ABI roots from exact source, verify its signer and run all
selected JVM tests plus 28 named Android instrumentation cases. The current
SDK package is Android API 37.0 (allow exact stable 37 alternative).
No production APK reuse or official release promotion. The focused runner's
20-minute limit excludes prerequisite jobs and queue time; do not promise
total delivery under 20 minutes without observed CI timing.

## Automatic A2 phone screen (single entry)

Start one audible recorded replay feed at 1× in an ordinary Grid/Main + strip
layout, enable Track map and tower and diagnostic logging. Open **Layout →
Diagnostics → Run automatic Plan A2 Rust benchmark**. Leave the network, quality,
layout and app foreground unchanged. The existing production scenario runner
performs matched same-anchor control/candidate comparisons and prioritizes all
12 eligible factors at a common workload before additional 1/4/8-feed counts.

Factors: selection shadow, selection/seek candidate, archive scheduler shadow,
metadata index, archive FIFO lanes, descriptor-only, native map pose, observer
overhead, atlas, instancing, row offscreen and fine tower sprites. Each measured
window is 12 seconds; the 30-minute screening budget reserves restoration time.
Unavailable, cancelled, fallback, and not-run attempts remain explicit; no
production promotion follows automatically. Physical/conditional backend work,
Slint and the separate inherited transport campaign are not part of this screen.

Export the `pitwall-plan-r-<run>-a2-summary.json` and all corresponding
`-a2-<index>.json` files in `Download/Pitwall/Benchmark/PlanR/`, plus the
same-session diagnostic logs. These include actual native process-event counts,
selection action receipts, CPU normalized by observed wall time, geometry,
resource samples, renderer evidence, APK/source identity and restoration status.
Comparator rejects missing identity, changed network, contaminated control,
unqualified renderer or unmatched scopes. Short internal comparisons are
screening measurements, not proof of scanout or full long-window qualification.
Run separately on Wi-Fi and mobile when comparing those networks.
