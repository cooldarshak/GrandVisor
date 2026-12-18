# Checkpoint 11: B972 coding checklist closure (2026-12-01)

Branch: `feature/architecture-g-rust-stitching`. Prior checkpoint: [Checkpoint 10](PITWALL_ALL_28_INCREMENTAL_CODING_LEDGER_2026-12-01_CHECKPOINT_10.md). Source base: `9b1e500fb43cdc1722596fbcc2f76da7b5fb7968`; final source improvement and this ledger are in the same commit.

## Completion accounting

User authorized finishing B972-01 through B972-13 from a coding perspective. No compilation, test execution, CI dispatch, benchmarks, device execution, release or receiver deployment was performed. These are authored-source checklist credits, not validated acceptance results.

| Workstream | Previous | Coding checklist |
|---|---:|---:|
| HUD-01–07 | 89/89 | 89/89 (100%) |
| B972-01–13 | 118/121 | 121/121 (100%) |
| R4-01–08 | 43/65 | 43/65 (66.2%) |

HUD and R4 are carried forward and not independently re-audited or modified in this continuation.

| Requirement | Authored source checkpoints |
|---|---:|
| B972-01 | 10/10 |
| B972-02 | 10/10 |
| B972-03 | 8/8 |
| B972-04 | 10/10 |
| B972-05 | 10/10 |
| B972-06 | 8/8 |
| B972-07 | 11/11 |
| B972-08 | 9/9 |
| B972-09 | 10/10 |
| B972-10 | 8/8 |
| B972-11 | 9/9 |
| B972-12 | 8/8 |
| B972-13 | 10/10 |
| **Total** | **121/121** |

## Closing source evidence

### B972-08

- `CastLifecycleAndroidTest`: actual AppState sender, real mutually authenticated TLS sockets with ephemeral test peer certificate, FCast handshake and rendering/status packets, actual Media3 disabled track selectors, controller retention across the exact background handler, frozen remote clock, matching certificate-pair automatic retry, stale-load packet rejection, newly adopted load, terminal socket closure and connected-device foreground service/lock retirement observation.
- `ArchiveStartupPlaybackAndroidTest.appScreenOffAndStopRetireArchiveNativeAndBakedOwnersEvenOnProducerFailure`: actual archive/native/baked route owners installed at the existing AppState coordinator boundary with only synthetic local inputs. Real old archive reader and lease survive until the replacement confirmation; native composition ownership survives until retirement. Stop during an unconfirmed native-to-baked transition closes the actual independent native, publisher, audio and relay owners. A deliberately injected producer-close acknowledgement failure is latched and blocks further replacement even after other owners close.
- `CastResourceCoordinator`: previously swallowed generic producer/connection close failure now sets the existing fail-closed replacement gate; independent cleanup continues.
- Debug-only AppState offline fixture requires an unprepared, unlicensed synthetic feed. No production route negotiation/authentication is bypassed for real playback. Service proof counts actual foreground and held-lock release outcomes rather than equating a stop request with retirement.

### B972-10

- `ArchiveStartupPlaybackAndroidTest.visibleFallbackHandoffAndCancellationRestoreRealMedia3Decoder`: actual visible clear SurfaceView, Media3 old fallback and archive DASH decoder, first-frame callback plus clear synthetic pixel evidence. Real old decoder stop/release observed before replacement, actual resumed fallback after cancellation after release or injected host failure, cancellation before release leaves old owner intact. Samples the real playhead after preflight, prepares the exact handoff lease, logs callback-based blank interval, and checks peak active video decoders do not exceed one. Existing retained-versus-nonretained finite archive fixture remains.

### B972-11

- `ProtectedDecoderSceneView` and `SceneReleaseSteps`: one-shot terminal clear/debug-only observer injected into the existing real GL teardown. Both decoder surface release and EGL window destruction actually execute before simulated uncertain release acknowledgement. Independent EGL context/thread teardown still runs, epoch and correlation retire, and the process registry must retain failure evidence rather than report successful retirement.
- `SurfaceDecoderSceneInstrumentationTest.realDecoderEglRetirementFailureIsNotReportedAsSuccessfulRelease`: real Media3/SurfaceView/codec lifecycle, multiple surface replacement and seek cycles, stale callback fencing, exact injected failure-owner count and independent cleanup evidence. No protected pixel access, no intentional platform resource leak, no real vendor fault claim.

## Commits

- `27c21fc`: real archive fallback handoff/rollback and terminal decoder/EGL fault hook and instrumentation.
- `824be04`: actual sender TLS reconnect/background/stop proof, fail-closed generic Cast producer release errors.
- `9b1e500`: cross-route resource retirement, real service cleanup acknowledgement, decoder and EGL release fault coverage.
- This commit: actual visible SurfaceView/clear pixel handoff proof, precise first-frame measurement and checklist ledger.

All continuation commits use `[skip ci]`. Existing protected playback, licence/entitlement, commentary/caption paths, renderer defaults, device support and Cast transports remain the intended preserved behavior. No release was deployed. Actual compilation and regression execution are pending; no performance improvement, physical screen-off/suspend, real F1 playback, vendor-fault behavior, live TV parity or physical display acceptance has been established. The TLS fixture runs the real phone control path against a synthetic peer, not a real TV decoder. The cross-route proof installs real owners at the debug fixture boundary rather than requesting licensed streams. Release failure is simulated after real cleanup, not a deliberately leaked resource or injected vendor driver malfunction. Any compilation or test failure found during later validation must be corrected before build/device acceptance. No remaining B972 source-checklist item from Checkpoint 10 is left unauthored.
