# GrandVisor Plan A3 — Revision 2
## Option 3: Single-owner Rust-native multimedia architecture and production qualification

**Date:** 10 December 2026
**Owner:** Darshak
**Status:** PROPOSED — implementation not approved
**Branch:** `native-rust`
**Parent branch:** `feature/architecture-g-rust-stitching`
**Exact parent:** `7a528a1f6da8f3018f8a2828313a4eb578e960ab`
**Product:** GrandVisor, Android application ID `app.grandvisor`
**Scope of this commit:** Planning document only. Do not implement, upgrade dependencies, change defaults, dispatch a build or merge into main without subsequent explicit approval.

This document consolidates the complete Option 3 research handover, independent December 2026 research, completed A2 physical screening, the initial A3 proposal and the owner's Revision 2 requirements about architecture quality, language boundaries, duplication and measurable value. It supersedes conversational A3 drafts, not the inherited functional and security requirements in A1/U/V/J/G. A2 remains an incomplete physical qualification, not a failed or fully accepted production release.

## 1. Executive decision

**Select Option 3 as the direction: one authoritative Rust-native multimedia engine and retained native viewer, integrated with the proven Android platform. Do not rewrite the application wholesale.**

1. Implement the Track map and Timing tower as genuinely Rust-owned retained renderers (state, interpolation/derivation, cached graphics resources and draw submission). This is not an additional Kotlin-to-Rust scalar arithmetic helper.
2. Make Rust the authoritative application/session intent reducer, media scheduler, eligible metadata/fragment storage owner and playback coordination engine. Transfer ownership in bounded, independently verifiable tranches.
3. Retain the existing working Rust Architecture G media processing. Improve actual media availability, reuse, preparation and progressive delivery instead of rewriting an already efficient stitcher.
4. Retain Media3 as the initial hardware player and qualified reference. Compare a native Rust-orchestrated official Android codec path independently, not as a foregone conclusion.
5. Retain necessary Android integrations (official DRM, MediaCodec, lifecycle, accessibility, IME, media controls, Keystore, notifications, Cast SDK). A Rust application still uses platform APIs and vendor libraries.
6. Consider native general UI only after viewer and engine results justify it. Reevaluate current Slint, not the earlier rejected backend snapshot. Neither Slint nor a custom UI is a mandatory replacement.
7. Adopt device-specific backend and memory policies only from measured phone/TV qualification. Same product and media engine; no unnecessary separate application.
8. Reject any migration that fails acceptance or produces no meaningful net benefit. Lower latency, lower CPU/GPU/RAM and better television behavior are success criteria, not percentage of source written in Rust.

The design is vetted at research and architectural level, grounded in inspected current source and measured evidence. It is **not yet a physically tested production architecture**. No claimed A3 speedup, CPU ceiling, native-player superiority or instant playback guarantee is justified before implementation and device tests.

## 2. Authoritative baseline and inherited obligations

Repository identity remains cooldarshak/the predecessor project (prior repository ), despite GrandVisor branding. Reference prior documents:

- [Plan A2](GRANDVISOR_PLAN_A2_RUST_FIRST_ARCHITECTURE_2026-12-09.md), [coding ledger](PLAN_A2_CODING_STATUS.json), [native activation](evidence/plan-a2-2026-12-09/native-runtime-activation.md), [qualification disposition](evidence/plan-a2-2026-12-09/qualification-disposition.md), [post-rename review](evidence/plan-a2-2026-12-09/post-rename-reconciliation.md).
- [Build 1174 control receipt](evidence/plan-a2-2026-12-09/grandvisor-control-1174.json). Build 1174's app bytes originate from Build 1170; its harness has a distinct source identity. Never label it as a fresh A2 APK.
- [A1 revision 3](PITWALL_PLAN_A1_REVISION_3_2026-12-09.md), [Build 1162 Wi-Fi review](PITWALL_BUILD_1162_WIFI_REPLAY_REVIEW_2026-12-09.md), [Plan J](PITWALL_PLAN_J_CROSS_DEVICE_RENDERING_CAST_AND_EVENTS_2026-12-03.md), [single-decoder layouts and casting](SINGLE_DECODER_LAYOUTS_AND_CAST.md).
- Review receipts in `docs/evidence/plan-a2-2026-12-09/resumed-specialists/`. These record substantial scoped source audits. Do not falsely claim every tracked file or every dependency was manually read. Remaining unreviewed boundaries are an explicit audit obligation, not a new open-ended full rewrite.

### 2.1 Build 1175 physical screening identity

- Successful CI run 48545385681 (prior repository actions/runs/48545385681), build 1175, application version 1.0.2350, source `e787233c7acfb10af6aaa1939a6d966f5d0117ff`.
- APK SHA-256 `06e3676d0664cf1a5abd5a7a653dd0ec57f5eee1a38b58c48fafe2cf9667d431`.
- Physical run 123739097 on Samsung Galaxy S22 Ultra SM-S908E, Android 16, validated Wi-Fi, 1x replay, Featured layout, Track map and tower on. 44 arms, 22 pairs, 12-second steady windows; ~15m35s. All 44 individual exports match the consolidated cells. Six text logs, 118,969 physical lines, include multiple process captures. Restrict measured group statistics to PID 16998 and elapsed 123739097–124673888 ms; deduplicate rotation and preserve the original raw data locally. No credentials or signed media addresses in committed reports.
- Raw evidence supplied in `pitwall-plan-r-123739097-a2-1.zip` and `pitwall-20261210-131624-968.log.zip`. User retains the original exports; no raw logs in this plan commit. Earlier partial run 120936766 stopped on Android Activity invisibility/stop, not a proven Rust crash or screen timeout. Parent HEAD 7a528a1f adds distinct foreground-stop diagnostics, not a proven playback speed improvement.
- 44/44 arms observed; 171/171 internal action readiness, geometry and programme checks passed; all sampled steady windows had one observed decoder. 26,871 reported rendered buffers, approximately 50 fps. 13/22 pairs MATCHED_SCREENING_ONLY; 9 unqualified. Original layout/selection and transient flags restored. No fatal exception or ANR observed. None of these facts establishes physical correct moving-picture, visible labels/CC/audio, GPU load, energy, or TV acceptance.
- A2 ledger: 32 IMPLEMENTED of 37; A2-00 OPEN, A2-28/29 BLOCKED_CONDITIONAL, A2-35/36 PARTIAL. Implemented dispositions include declined experiments. A3 inherits all unresolved evidence and user-visible functionality, not a fabricated 100% A2 closure.

### 2.2 Recalculated baseline

CPU is process CPU time / observed wall time; 100% = one logical core. PSS is MiB, median of per-arm medians. These are descriptive cross-factor distributions, not causal whole-A2 performance deltas or a paired comparison with 1174.

| Feed count, BOTH overlays | Control CPU median | Candidate CPU median | Control PSS | Candidate PSS | Source qualification |
|---|---:|---:|---:|---:|---|
| 1 | 138.01% | 138.63% | 445.37 | 448.74 | 540p → 1080p adaptive transition, all pairs unqualified |
| 4 | 153.82% | 155.62% | 529.26 | 531.53 | 960×540 per feed in sampled comparisons |
| 8 | 150.71% | 151.03% | 642.53 | 644.49 | 480×270 per feed in sampled comparisons |

Eight-feed peak sampled candidate PSS ~811.8 MiB. Thermal status 1 in all 176 steady system samples. Neither equal-quality scalability nor TV results may be inferred. The benchmark's actual provider was Standard/OkHttp, not a Rust transport qualification.

| Factor | 4-feed CPU candidate minus control, pp | 8-feed delta | Interpretation |
|---|---:|---:|---|
| Selection shadow | +8.15 | +0.30 | Diagnostic duplication; no useful speedup |
| Selection candidate | −1.20 | −0.73 | Real scalar activation; no large benefit |
| Scheduler shadow | −0.70 | Unqualified | Fifth metadata callable rejected in 8-feed trace |
| Metadata index | +5.80 | +4.01 | 18 + 34 misses, zero candidate hits |
| Native lane | +2.89 | +4.62 | Actual decisions exercised; duplicated policies persist |
| Map pose | −13.17 | −0.10 | 924/907 native draws; not native full-map rendering |
| Fine tower sprites | −2.80 | Not tested | Verified GLES candidate, not Rust renderer; PSS/work increased |
| Atlas, instancing, row offscreen | Unqualified | Not tested | Embedded HWUI receipt format mismatch; raw GLES swaps available |
| Descriptor only | Unqualified | Unqualified | Zero DESCRIPTOR_CREATED events |
| Detailed observer | −4.88 | Not tested | Counterintuitive short pair, underscores noise; not benefit claim |

Map four-feed fresh samples 56.55→54.06 Hz, maximum gap 44→73 ms. Eight-feed no meaningful CPU reduction. Fine tower PSS ~599.9→629.7 MiB and mean sample-submit work ~10.0→18.8 ms. Do not promote from these short samples. One-feed map 145.1→138.6% is unqualified due changing rendition.

### 2.3 Playback and responsiveness

| Internal readiness (not actual physical first picture) | Control median ms | Candidate median ms |
|---|---:|---:|
| Cold single-feed restart | 832 | 823 |
| 1→4 selection | 4410 | 5067 |
| 1→8 selection | 4449 | 5351 |
| 4-feed seek | 1234.5 | 1283 |
| 8-feed seek | 954 | 514 |

Across qualified heterogeneous four/eight-feed pairs, median selection paired delta +506/+1085 ms; eight-feed seek median delta −382 ms (5/5 directionally faster). This is not causal proof of a particular factor. No independent physical first-picture timestamps.

Actual benchmark archive-group records: 367 groups, median fetch 749 ms, compose 23 ms, total 771 ms, maximum total 2295 ms; aggregate fetching / group production wall time 96.75%. This is **not** 96.75% of tap-to-picture latency. The 39 composed preparation records in PID 16998 include one prebenchmark; all have earlyNativePrefix=false; 375 fragment records including pre/post captures use COMPLETE_DOWNLOAD. Standard did not prove progressive early delivery. Median prepare→codec callback ~1014 ms, prepare→first fragment read ~820 ms, fragment read→codec callback ~169 ms (39 startups). Cannot attribute all to Media3.

Campaign counters 5685 opened, 5683 closed, 5148 complete, 14 partial, 521 categorized failed (410 INTERRUPTED_IO, 111 CANCELLED_CALL), 2 in flight at sealing; cancellations are not all outages. ~2.71 GB received; counted actual h2 5266, unknown 417. No source cache hits. One logged load-error was ArchiveWarmupCancelledException, not evidence of service outage. Two main-thread stalls before the benchmark: 3736 ms on earlier process with stack unavailable; 1789 ms on benchmark process before run, with ~1132 ms run-queue delay and ~760 ms main CPU. Investigate CPU scheduling and allocation/work; do not claim a proven owning method.

Historical Build 1166 one-feed OFF 69.43%, TOWER 84.41%, MAP 133.63%, BOTH 138.94%; incremental map +64.20 pp/tower +14.98 pp; not additive in all cases. Four/eight BOTH 162.72%/172.37%, 1→4 median 2.403s, 4→8 median 4.427s. Different app/build/workload, historical motivation only. Establish fresh matched OFF/MAP/TOWER/BOTH on 1175. GPU/energy/TCL data absent.

### 2.4 Concrete existing problems to resolve first

| Source | Confirmed fact or hypothesis | Proposed correction and test |
|---|---|---|
| `PlanVOverlayComparison.kt`, `PlanJEmbeddedHwui.kt` | Verifier expects tower HWUI:composition= while actual role emits embedded_hwui_frame_commit composition=. Atlas/instancing actual map swap counts 705/713, but comparisons rejected. | Parse exact role/backend and allowed commit receipt formats, retain strict per-window swap proof, owner identity and rejection on malformed/fallback/stale data. |
| `ArchiveMetadataSchedulerShadow.kt`, `demand_scheduler.rs`, `jni_bridge.rs` | JNI metadata open hardcodes four lanes; fifth mandatory actual start rejected. Model mismatch, not native transport fault. | Derive actual admission limit and queue semantics from effective provider policy; distinguish queued/running/dropped; replay real trace, 1/4/8 plus concurrency/fault fixtures. Never loosen real bounds to satisfy shadow. |
| `FiniteArchiveMetadataReuse.kt`, `PlanA2AutomaticRunner.kt` | Native misses only; cold intervention tests execution but not benefit. | Exact cold/warm scope and same selected resource consumption; hit/miss/expiry/authorization/no-store tests; cache warm cost accounted. |
| `AppState.makeFeed`, `FeedPlayer.kt` | descriptorOnly depends on deferClearOrdinaryPrepare; no actual creation in screened arms. | Trace eligibility of valid clear deferred route; create real eligible workload or explicit unavailable. No materialization just to measure. |
| `PlanA2AutomaticRunner.kt` | Single-feed quality changes in all arms; matched comparator correctly rejects. | Fixed existing available quality, or stabilized measured rendition; reject changes. Preserve quality behavior outside diagnostics. |
| `HevcArchiveVodSession.kt`, `ArchiveCompositionStartup.kt`, native media delivery | Fetch contribution high, no early prefix in Standard. | Attribute exact selection and group stages; qualify existing progressive route, cache and shared work. No rewrite of stitcher based on these numbers. |
| Activity foreground/lifecycle | Earlier stop correctly retired hidden controller, generic message fixed at parent. | Preserve stop on loss of visible workload; export exact partial reason; no hidden benchmark or fabricated completion. |

## 3. Non-negotiable product contract

Preserve Android 12/API 31+, phones/tablets/foldables and Android TV, arm64-v8a and armeabi-v7a plus existing x86/x86_64 CI. Key physical endpoints Samsung S22 Ultra and TCL 55C655 2 GB class (recheck exact ABI, decoder, GPU/OS and supported media formats). Existing branding, application ID, upgrade/settings and layouts remain unchanged.

Single-decoder default, multiple-decoder compatibility mode, direct single feed, supported 1/4/8 and other existing eligible counts. Only existing verified Rust stitching on admitted routes; no JVM stitcher fallback. Authorized F1 account/login/entitlement, official Widevine/CDM, Android hardware codec and proper secure output. Preserve authorized TCL software DRM setting if supported. No DRM bypass, key extraction, insecure protected buffers, unauthorized capture or redistribution. No assumption all protected feeds can be composed. Clear and protected routes strictly distinguished.

Live/replay, seek, pause, 1x/1.5x, audio/commentary, captions/radio, quality per feed, recovery and route changes, screen-off/background policy, layout add/remove/replace and 5→1 expansion with map and tower continuously on. No quality downgrade to inflate performance; existing adaptive policy may select quality but matched benchmark must verify actual cadence and resolution. Preserve deliberate free/snap layout overlaps, resize, map labels/driver identity/callouts, event flags, timing fidelity, tower P1-first order, opacity, font/dot size, saved layouts, accessibility, IME, D-pad and focus. Preserve both GrandVisor and official Google Cast routes and receiver synchronization. Pit Circle lower priority, not removed.

No paid dependencies or new service unless separately justified and approved. No copied proprietary interfaces/assets; use existing user-approved design. License check each borrowed module; where unclear use public architecture ideas only.

## 4. Research findings and candidate decision register (10 December 2026)

Research approach: live read-only GitHub metadata, latest release queries where available, pinned implementation files and primary engineering articles. Repositories examined have different workloads/hardware. No upstream APK/device benchmark was executed. Do not extrapolate server or desktop results, beta idle memory or GitHub stars to our phone/TV. Crates.io metadata unavailable; verified GitHub release tag or inspected commit is a research anchor, **not** an automatic dependency upgrade. Check actual license files, transitive dependencies, Rust MSRV and supported API/ABI at adoption. All dependency sizes must be measured in signed APK and actual runtime/PSS; repository size is not binary size.

### 4.1 Industry evidence

| Primary source | Scope and real lesson | Limitation |
|---|---|---|
| [Android memory-safe native adoption](https://security.googleblog.com/2022/12/memory-safe-languages-in-android-13.html) | Keystore2, connectivity and other platform subsystems use Rust; memory safety, platform interfaces. | Not a third-party Rust player benchmark. |
| [Cloudflare Pingora](https://blog.cloudflare.com/how-we-built-pingora-the-proxy-that-connects-cloudflare-to-the-internet/) | Reported ~one-third CPU/memory vs previous server proxy infrastructure; connection reuse and design changes. | Server workload; no guaranteed mobile HTTP benefit. |
| [Discord Read States](https://discord.com/blog/why-discord-is-switching-from-go-to-rust) | Eliminated specific GC-related tail latency by replacing a measured service. | Neither Android UI nor video decoding. |
| [AWS Rust](https://aws.amazon.com/blogs/opensource/why-aws-loves-rust-and-how-wed-like-to-help/) | Firecracker and critical infrastructure; safety and ownership. | Infrastructure, not UI. |
| [Mozilla Stylo](https://hacks.mozilla.org/2017/08/inside-a-super-fast-css-engine-quantum-css-aka-stylo/) | Parallel style subsystem integrated in larger browser. | Different workload. |
| [Meta Rust](https://engineering.fb.com/2021/04/29/developer-tools/rust/) | Safety and infrastructure adoption. | No evidence of complete Rust Android app. |
| [Microsoft Windows bindings](https://github.com/microsoft/windows-rs) | Native Rust calls platform interfaces. | Windows-specific. |
| [Media3 preload manager](https://developer.android.com/media/media3/exoplayer/preloading-media/preloadmanager), [customization](https://developer.android.com/media/media3/exoplayer/customization) | Prioritized preload and replaceable load/source policy. | Need GrandVisor's exact multi-source workload; not a drop-in solution. |
| [Android NDK Media](https://developer.android.com/ndk/reference/group/media), [SurfaceView](https://developer.android.com/reference/android/view/SurfaceView), [GameActivity](https://developer.android.com/games/agdk/game-activity) | Hardware decoding and platform boundaries, native window lifecycle. | API availability/protection/device behavior must be tested. |
| [Swappy](https://developer.android.com/games/sdk/frame-pacing), [Vulkan](https://developer.android.com/games/develop/vulkan/overview), [FrameTimeline](https://perfetto.dev/docs/data-sources/frametimeline) | Frame pacing and trace-based output verification. | App swap/decoder callback alone is not scene scanout. |
| [Android memory](https://developer.android.com/topic/performance/memory), [AAudio](https://developer.android.com/ndk/guides/audio/aaudio/aaudio) | Pressure and native audio tradeoffs. | May not replace mature platform player. |

Netflix engineering article access was blocked; no claim about its client language, nor unverified claims about YouTube, Sky or F1 internal implementations. Apply demonstrated startup principles (demand-based preparation, available first media, reusable connections, hardware decode, continuity), not proprietary internals.

### 4.2 Real applications and architecture references

| Project and inspected pinned sources | Decision |
|---|---|
| **Flectar Mail** ([314294e](https://github.com/flectar/mail/tree/314294e8135abe9008e5b4b56955f0717e410047), v0.1.0-beta.1 Dec 3; AGPL-3.0 metadata). `Cargo.toml`, [src/main.rs](https://github.com/flectar/mail/blob/314294e8135abe9008e5b4b56955f0717e410047/src/main.rs), [src/app_runtime.rs](https://github.com/flectar/mail/blob/314294e8135abe9008e5b4b56955f0717e410047/src/app_runtime.rs), `src/platform/android.rs`. Slint retained rows by stable IDs, one Tokio runtime owner, platform integration, several patched rendering dependencies. | Adapt lifetime/retained row concepts; not the entire email/HTML stack. Idle private-memory claim incomparable with video PSS. Source reuse requires applicable permission/obligations. |
| **WinRust** ([c46def6](https://github.com/Lemxy/WinRust/tree/c46def6e53f3c747c3c514b2b401f93291d2b04e), v0.8.1 Dec 8, Apache-2.0 metadata). `Cargo.toml`, `plugins/chrome-rs/src/layout.rs`. | Architectural inspiration for small native platform-aware apps. Win32 APIs unsuitable for Android. |
| **Maglev** ([e38ed92](https://github.com/Kaos599/Maglev/tree/e38ed92af79e9945a3eaecb63f4dc4d764926000), v1.5 Dec 8, GPL-3.0 metadata). [EngineHost.kt](https://github.com/Kaos599/Maglev/blob/e38ed92af79e9945a3eaecb63f4dc4d764926000/modules/maglev-engine/android/src/main/java/com/maglev/engine/EngineHost.kt), [govern.rs](https://github.com/Kaos599/Maglev/blob/e38ed92af79e9945a3eaecb63f4dc4d764926000/native/maglev-core/src/http_dl/driver/govern.rs), scheduler. | Adapt eligible ownership, bounded network and lifecycle patterns. Downloader throughput differs from imminent presentation deadlines. Confirm actual reuse permission/version. |
| **ALVR** ([4401c90](https://github.com/alvr-org/ALVR/tree/4401c90e11bc73bd115bde46a198892f93cf7829), MIT metadata; active Nov 2026). [Android decoder](https://github.com/alvr-org/ALVR/blob/4401c90e11bc73bd115bde46a198892f93cf7829/alvr/client_core/src/video_decoder/android.rs). | Reference native hardware-codec sink/source, queues and retirement. VR hardware-buffer workload, not authorized adaptive/DRM player. Do not transplant unsafe thread assumptions or frame queues unchanged. |
| **Mullvad** ([3afb027](https://github.com/mullvad/mullvadvpn-app/tree/3afb02799ec36910281d24642302fe414768c63b), Android/2026.13; GPL-3.0 metadata), `mullvad-jni/src/lib.rs`; **Signal** ([99d56dd](https://github.com/SignalApp/libsignal/tree/99d56dde75071cfdb886d3fefb41da3dda409f10), v0.109.2; AGPL-3.0 metadata), `rust/bridge/jni/src/lib.rs`. | Reference real mobile native-core/platform split; no reason to adopt VPN or cryptographic libraries. |
| **Mozilla Application Services** ([d4d3c6d](https://github.com/mozilla/application-services/tree/d4d3c6de1d0d97e0635ad73bf8a7cb7b240b87e0)), `components/places/src/lib.rs`; **Rio** ([353efbc](https://github.com/raphamorim/rio/tree/353efbccb8e19ac38a340d295027ab119c9163f9)), `frontends/rioterm/src/scheduler.rs`, glyph registry. | Reference service boundaries, event deadlines and glyph reuse. No measured mobile-video benefit. |

### 4.3 Library/backend selection and evidence

| Area | Winner / candidate and evidence | Alternative and decision |
|---|---|---|
| Native host | Existing Activity/Android View/Surface integration; reuse narrow [ndk NativeWindow](https://github.com/rust-mobile/ndk/blob/761020ca5c98e63d7508dc72b9332baee58a36c6/ndk/src/native_window.rs) acquire/release. | android-activity 0.6.1 GameActivity/NativeActivity only full-UI feasibility; avoid replacing proven host upfront. |
| FFI | Existing JNI-rs =0.21.1 and typed versioned messages; latest verified 0.22.4 not an automatic upgrade. | [UniFFI buffer ownership](https://github.com/mozilla/uniffi-rs/blob/584e99cffb10f9c2a40b61f4b50ef3ee97dba2ff/uniffi_core/src/ffi/rustbuffer.rs) optional low-frequency service bindings, not per-frame hot path. |
| Initial GPU | EGL/OpenGL ES via [glow 1558760](https://github.com/grovesNL/glow/tree/1558760f3a1c8ca7f6309415b7e406abd9861079), inspected native binding and manifest 0.18.0. Reuse existing OverlayGlSprites/instancing and EGL/Swappy experience. | [wgpu e75495c](https://github.com/gfx-rs/wgpu/tree/e75495c3d08410071d69344acee76beb1bac2ff8), v31.0.1, inspected wgpu-hal GLES/EGL and Vulkan adapter paths. Independently benchmark Vulkan/default GLES where supported; heavier abstraction/compiler stack, feature/MSRV/driver/ABI gates. Direct Vulkan/ash defer unless measured need. |
| Vector/glyph | Retained native geometry and bounded atlas; [Vello multi_atlas.rs](https://github.com/linebender/vello/blob/8f5ff2a2e65ad4309f313592850a4551029dc644/vello_common/src/multi_atlas.rs) v0.12.1 project, atlas allocation pattern. | Full Vello compute-centric renderer conditional; Skia/rust-skia Android build inspected, extra native graphics stack only justified by measured general UI. Do not import Filament/Bevy complete engines for map dots/rows. |
| Layout | Existing approved layout geometry authoritative; [Taffy cached tree](https://github.com/DioxusLabs/taffy/blob/6d53ad8f1512974d8bdeb9d1a298702388106173/src/tree/taffy_tree.rs) v0.16.1 for optional general layout, dirty-node invalidation. | No need for general CSS DOM on HUD. |
| Text | Choose one after parity: [Cosmic Text swash cache](https://github.com/pop-os/cosmic-text/blob/b07cb90a872cb9fec7fea1c72d734f81907fe3ad/src/swash.rs) 0.19.0 and [Parley Fontique Android fonts](https://github.com/linebender/parley/blob/5a15ec0e70c9bf94a2c515877554f06dd625d80a/fontique/src/backend/android.rs) 0.14.0. Measure shaping, fallback, glyph cache, multilingual captions, font scaling. | Existing Android text services where more appropriate; no simultaneous duplicate font stacks on viewer. |
| General UI | Compose initially. Reconsider **Slint v1.19.1** (Nov 24), [Android adapter pinned release](https://github.com/slint-ui/slint/blob/v1.19.1/internal/backends/android-activity/androidwindowadapter.rs). Current source fixes old focus loss and scroll issues, explicit low-memory resource handling, Skia-backed Android renderer; accessibility/TV/input/video hosting not yet qualified. | Blitz/Dioxus Native [Android AccessKit adapter](https://github.com/DioxusLabs/blitz/blob/32125f8788477a11d0a893e6b930ecdf2239e409/packages/accesskit_xplat/src/platform_impl/android.rs) GameActivity integration but empty focus/window-bound methods. Xilem 0.5.0 Android examples/retained tree experimental; egui 0.38 immediate mode tools; Iced 0.14 event model inspiration. No full UI dependency until parity and benefit, license and APK/PSS gates. |
| Player | Retain Media3 1.11.1 Android; [DefaultPreloadManager](https://github.com/androidx/media/blob/8c6678b657ede1e7883fc164ef73ed483c7796c3/libraries/exoplayer/src/main/java/androidx/media3/exoplayer/source/preload/DefaultPreloadManager.java), ExoPlayerImplInternal and DefaultDrmSessionManager reviewed at same commit. Reuse suitable preloading/player facility with custom eligible multiview source policy. | Native player challenger via official codec. [ndk MediaCodec configure](https://github.com/rust-mobile/ndk/blob/761020ca5c98e63d7508dc72b9332baee58a36c6/ndk/src/media/media_codec.rs) simple wrapper passes null crypto: not a complete secure-player implementation. Clear pilot only. Official DRM/platform API path remains. |
| Containers/audio | Keep existing Architecture G validated CMAF/BMFF/HEVC, platform audio and captions. | GStreamer bindings [playbin](https://github.com/GStreamer/gstreamer-rs/blob/5b2d3b98b175d52b1492de0423c70dbfae2cff19/examples/src/bin/playbin.rs), AHardwareBuffer allocator; [Rust reqwest source plugin](https://github.com/GStreamer/gst-plugins-rs/blob/fe1132c465530186702d378d39e6514160c2007a/net/reqwest/src/reqwesthttpsrc/imp.rs). Useful source/backpressure patterns, heavy C/plugin runtime and custom protected route integration; not chosen. Symphonia [buffered source](https://github.com/pdeljanov/Symphonia/blob/a0fded45fa47152393f544ce1a65fa56c9b3a46a/symphonia-core/src/io/media_source_stream.rs) audio/container reference; no software video decoder replacement. alfg/mp4-rust inspected older activity Aug 2023, no advantage over current validated parser. Oboe/AAudio use only if native audio experiment qualifies; no extra sink in ordinary playback. |
| Runtime | Existing Tokio =1.48.0 one service lifetime, [bounded mpsc and capacity reservations](https://github.com/tokio-rs/tokio/blob/b1ad42971fd0ea99fbb189127131d7a38d7dd0d5/tokio/src/sync/mpsc/bounded.rs); latest verified 1.54.1. | No per-feed runtime, unbounded queue or unrelated executor replacement. |
| HTTP | Existing Reqwest =0.13.2 Rustls H2/H3 candidate; release 0.13.5; [H3 single connection pool](https://github.com/seanmonstar/reqwest/blob/11ea959bc35f0b221afff7277ccc2388b05752b8/src/async_impl/h3_client/pool.rs), Quinn stream and Rustls reviewed; 0.23.48 Rustls release. | Keep OkHttp/Cronet qualified provider comparison; no direct Hyper+Quinn second independent stack unless measured need. Actual negotiated ALPN, TLS/platform trust, proxy, recovery required. No forced H3. |
| Storage | Existing immutable media leases/compact indices and Android preferences; optional SQLite/rusqlite for identified durable high-cardinality index only. | No media-hot-path disk/DB roundtrip or duplicate authority. Keystore remains Android. |
| Serialization, logs, build | Compact typed packets; Serde for low-frequency suitable structures; bounded redacted tracing where justified. Existing Cargo locked stable 1.91.1, cargo-ndk, NDK/Gradle four-ABI CI. | Do not introduce JSON per frame or dependency solely because Rust. Profile dependency size, ABI support, security updates and actual CI deltas. |

Initial dependency pins remain `native/architecture-g/Cargo.toml` and app Gradle: JNI 0.21.1, Tokio 1.48.0, Reqwest 0.13.2 (Rustls/H2/H3), sha2/tower; API 31 minimum/target 36; existing Media3/Cast/Compose. Research candidates may require a newer stable compiler (e.g., check actual pinned release MSRV); never combine toolchain/dependency and architecture experiments without separate baselines. For each introduced dependency require resolved SPDX/NOTICE, feature-pruned Cargo tree, binary/ABI link receipt, actual loaded libraries and memory delta, maintained release, independent rollback. No third-party code copied in this document commit.

## 5. Single-owner architecture — Revision 2 binding contract

**Multiple languages are not inherently slow.** Kotlin and Java share Android managed runtime; the relevant costs are managed/native crossings, marshaling, copies, synchronization, allocations and duplicate work. Eliminating a language does not eliminate GPU drivers, kernel, CDM or codec APIs. Our architecture must make handoffs infrequent and ownership explicit.

```
 Android platform (Activity, permissions, identity/Keystore, input, accessibility,
 notifications, official Cast, secure video surfaces and MediaCodec/CDM)
       | typed intents / lifecycle / platform completion / surface leases
       | no per-driver, per-row, per-primitive JNI
       v
 Rust core (one intent/session generation authority and media clock)
   |-- demand scheduler -> selected authorized HTTP provider -> bounded media leases
   |-- validated metadata + fragment cache -> existing Architecture G -> player adapter
   |-- timing ingestion -> compact driver/timing state -> retained HUD renderer -> GPU
   |-- published immutable UI/layout snapshot -> Compose shell or qualified native UI
   '-- diagnostics -> bounded measurements, no hot-path JSON or double state authority

 clear video: existing eligible native media composition -> hardware decoder/output
 protected video: authorized platform secure/CDM/codec route only
 overlay: independent/composited platform-allowed HUD surface; no local video readback
```

| Ownership | Authoritative final accepted route | Adapter responsibility and removal |
|---|---|---|
| Session intents, committed selection, desired/control revisions | Rust session core | AppState conveys user/platform events; retains safety/authorization/platform effects, not duplicate reducer. |
| Clock | One actual media playback clock anchored to hardware/platform time, Rust owns derived projection | Player supplies exact timestamps, seeks and discontinuity/effect receipts; no parallel free-running replay clock. |
| Scheduling | Rust demand/admission and deadlines | Actual provider owns its I/O until completion; no duplicate Kotlin foreground/optional queues or second scheduler executing the same policy. |
| Cache/bytes | Rust validated storage and explicit leases | Media3 adapter may consume by bounded read-only interface; no unnecessary full duplicate media bodies, metadata copies or two authoritative eviction indexes. |
| Map/tower | Rust compact timing, geometry, label/row state, render resources, submission | Android supplies surface/input/accessibility semantics; no Kotlin draw/calculation for accepted native HUD route. |
| Codec, audio, DRM and secure surface | Android platform/qualified player | Rust coordinates requested changes via acknowledged commands; never invents actual output/authorization. |
| Settings/layout | One data model, Rust eventually owns accepted logic | Android backup/preference persistence and UI; do not duplicate durable state. |
| Platform services and Cast | Android official APIs and existing receiver contracts | Rust provides accepted timing/session snapshots; keep sanctioned routes and separate actual media owner. |

### 5.1 Exact interface and lifetime rules

- Versioned coarse commands: select/add/remove/replace, seek/latest-target, speed, quality, commentary, pause/resume, settings, route, lifecycle, surface available/retired, network epoch, memory pressure. Proposed message fields session ID, generation, monotonic sequence, deadline and payload version; exact result and terminal error. No raw credential or URL in logs. Actual platform output callbacks tagged with owner/generation.
- One bounded reliable command/event channel for non-droppable ownership transitions, acknowledgments and errors; latest-value coalescing only for replaceable poses/seek intents/settings where semantics permit. Bounded per-class queue and byte caps; never silently drop mandatory events. Terminal retirement proof or explicit pending/failure state.
- Batch immutable timing updates on data revisions, publish a retained compact snapshot. Native renderer reads its own state without repeatedly reconstructing whole Kotlin lists or passing every driver/row through JNI. Native direct buffers have explicit lifetime, bounds, alignment, ownership and release; not arbitrary shared mutable pointers. Reuse frame scratch; no unbounded allocation or unsafe borrow beyond generation.
- Android main thread posts nonblocking intent, never waits synchronously for network, codec, graphics or slow retirement. Dedicated bounded native workers; EGL context owned by exact render thread; decoder/platform effect executor owns platform objects; one runtime, explicit cancellation and join/drain policy. Never hold locks during blocking I/O or cross-language callbacks.
- GPU resource generation invalidated on surface/layout/config change; retire exact old surface after confirmed use, no stale submit/draw after destruction. Pause/hide releases optional work or stops draws; low-memory trim honors in-use buffers and leases.
- Rollback must be atomic: freeze/retain incumbent valid presentation, candidate stages separately, accept only exact readiness/correct mapped output, retire previous owner only when safe. On failure restore previous exact owner or explicit supported fallback after retiring candidate; never keep both authorities running. Fallback separately logged.
- Security and correctness checks remain mandatory, even after duplicate computational policy retired. Platform permission, account/network epoch, secure surface and codec acknowledgments are not redundant Rust computations. Never remove necessary validation to lower CPU.
- No permanent parity/shadow duplication. Temporary diagnostic comparison only, explicit and bounded; production qualification requires actual replacement, reference disabled on this route and proof of no duplicate draw/model/schedule/cache acquisition. Inactive fallback implementation may remain until safely retired. No milestone counted as migrated because Rust code compiles or a switch exists.

### 5.2 Proposed module responsibilities (names are proposals, not existing files)

Extend existing native crate/workspace instead of restart: `session` (reuse session_core/channel/control_policy), `demand` (demand_scheduler, lane_candidate), `media_store` (fragment_storage, metadata_index and validated ownership), `delivery` (media_http, progressive_network, media_delivery, existing G), `timing` (compact_timing/replay_positions/overlay_geometry), `hud` (new retained renderer owner with backend abstraction), `platform_bridge` (versioned JNI/Android adapter), optional `native_player` and `native_ui` isolated until qualified. No redundant general-purpose framework; exact file-level split follows implementation audit, not speculative unverified filenames.

## 6. Workstream designs and exact reuse/replacement

### 6.1 Timing, Track map and tower

Current source boundaries inspected: `LiveTiming.kt`, `DriverTiming.kt`, `RollingTimingIndex.kt`, `TrackMap.kt`, `MapDotMotion.kt`, `NativeMapPoseCandidate.kt`, `OverlayPositionSampler.kt`, `OverlayHudScheduler.kt`, `OverlayPoseSlots.kt`, `OverlayGlSprites.kt`, `OverlayInstancedSprites.kt`, `OverlayAtlasLayout.kt`, `OverlayTowerSampler.kt`, `TowerRegionVisualKeys.kt`, `TowerHeaderTextCache.kt`, `TowerTextWidthCache.kt`, `TvTowerRow.kt`, `PlanJEmbeddedHwui.kt`, native `compact_timing.rs`, `map_pose.rs`, `overlay_geometry.rs`, `replay_positions.rs`. Prior specialist receipts cover wider source.

Map today native pose candidate creates a direct packet from Kotlin list, JNI computes positions, Kotlin presentation consumes them. Replace entire hot loop, not just arithmetic. Circuit geometry uploaded once per geometry/projection/config revision. Track driver IDs in compact native indexed slots, render interpolation from authoritative playback time, exact event/seek and label/callout layout. Preallocate vertices/indices/instance buffers, reusable bounded glyph/sprite atlas with font/size/fallback/color/config keys. Driver moving does not rebuild circuit or glyph texture. Draw batched/instanced with device-supported GLES. Demand clock schedules movement only when shown and playing; metadata changes bypass motion cadence; preserve replay lag calibration, interpolation, overlap, accuracy and visual cadence. Compare actual fresh samples/gaps against control at same quality, not silent frame-rate reduction.

Tower retains fixed driver identities, sort/rank, sector/time values, versioned dirty bits and stable row/text keys. Compute derived state once per timing revision; invalidate changed rows, not entire list. Structural changes (order, font scale, width, event, resize) update correct necessary geometry. Shape and rasterize text with one selected text engine; preserve all timing and callout semantics. Compare retained draw vs existing HWUI row-offscreen on matched scene. Damage/partial updates must reduce real work; no assumption compositor cost vanishes. Compare one shared transparent HUD surface vs separately retained map/tower surfaces, preserving layout overlap/z-order, resizing and authorized secure-video constraints. One common timing state and scheduler; no duplicate full framebuffer/local encoder. Native renderer initial GLES; backend-neutral scene command model only as simple as justified. wgpu/Vulkan challenger after attribution; no dependency in default APK until proven.

### 6.2 Media/startup

Current relevant owners: `AppState.kt`, `PlaybackWorkCoordinator.kt`, `SelectionTransitionCoordinator.kt`, `FeedPlayer.kt`, `ArchiveCompositionStartup.kt`, `ArchiveWorkAdmission` in `tiled/ArchiveBufferPolicy.kt`, `HevcArchiveVodSession.kt`, `F1HlsFeedCapture.kt`, `FiniteArchiveMetadataReuse.kt`, native `session_core.rs`, `demand_scheduler.rs`, `fragment_storage.rs`, `media_http.rs`, `progressive_network.rs`, `media_delivery.rs`. Reuse verified HEVC/CMAF/BMFF and protected-route policy unchanged unless a demonstrated correctness issue. Keep existing video geometry/codec ownership and A1 handoff tests.

On selection: accept latest authorized intent; maintain existing moving picture/audio as possible; identify exact accepted replay position, source set and compatible quality/offer, reuse unchanged source metadata/leases; schedule required inputs first (foreground reserve), cancel irrelevant speculative work, validate required bytes, prepare eligible composition/decoder; only commit logical/display state on exact current route and first correct presentation receipt; retire obsolete owners. If incompatible, explicit safe fallback. Single-feed starts independently direct. Layout-only change should not rebuild/restart identical source.

Priority classes: imminent correct first picture, active playback deadline, required accepted metadata, bounded likely selected warmup, optional future. Actual provider concurrency/cancellation and byte budgets enforced including background; no shadow doubling. Long-lived pooled authorized connections; strict account/network/offer scope, range/response validation, cache TTL/no-store. Native metadata and fragment index tied to real leases and exact hit consumption; no DB disk path for in-memory hot cache. Separate pre-wire admission, DNS/connect/TLS, headers, first byte, source-tail/body completion, parse/validation, group ready, composition, prepare dispatch, decoder first output and correct moving presentation. Attribute slowest required source and serial work, measure cold vs warm at matched network/resolution. Validate eligible progressive delivery on actual clear media route with existing validated coverage/ownership; compare complete delivery, never weaken correctness or protected route. Real media absent cannot be decoded instantly; aim sub-second where bytes ready and minimize retained-picture freeze, not spinner concealment.

### 6.3 Player, general UI and platform

Media3 initially, narrow platform player adapter using current source facilities and real decoder/track/output acknowledgments. Independent clear native player comparison isolates identical bytes and actual codec/output, using official NDK media APIs and RAII native-window ownership; no generic player/framework or software-decode substitution. Include audio clock and sync, commentary, speed, subtitles, seek flush, adaptive changes, failure/retirement and direct/composed/multiple-decoder routes. Protected route only official platform contract; native experiment declined on missing legitimate protection parity. No custom DRM implementation.

General UI remains Compose for login/settings/accessibility while Rust viewer engine matures. Slint stable current feasibility includes same fonts/assets, layout, accessibility semantics, TV D-pad and focus, input/IME, foldable/rotation, surface layering, low-memory and lifecycle. The old scroll/focus bugs were corrected upstream, do not automatically re-reject; still no proven complete secure-video host. If viable and meaningful benefit, gradually transfer viewer chrome and general UI state without duplicating authoritative model or shipping two active rendering toolkits. No Slint production dependency before gates. Taffy conditional on general layout need; custom retained HUD stays task-specific. Retain Android official services and existing Cast SDK/receiver. Cast uses sanctioned existing session, receiver timing epochs, captions/audio and appropriate clear/protected routes; no hidden capture of protected content or unnecessary local encode.

## 7. Ordered implementation checkpoints (A3-01–47)

Each numbered checkpoint is **planned**, not coded. Every checkpoint must record current owner, new owner, dependency/feature selection, removal list, exact source/ABI tests and measurement receipt, qualification/rollback. The register below is the design-level implementation specification; proposed changes only. Cross-cutting gates 38–47 apply from the first phase, not postponed until the end. A checkpoint may be accepted as retained/declined/conditional when evidence warrants it, but never marked activated or performance-qualified without proof.

### Phase 0 — evidence and safe control (before new hot-path work)

| ID | Evidence and exact proposed work | Required gate / rollback |
|---|---|---|
| A3-01 | Freeze exact 1175 APK/source control; parent 7a528 diagnostics distinctly; retain 1174 historical control. Verify source/ABI/signature, content, measurement schema. | Immutable receipt; no claim cross-build paired gain without actual pair. |
| A3-02 | Correct existing `PlanVOverlayComparison` embedded HWUI receipt grammar, native metadata four-lane mismatch in `jni_bridge`/model, descriptor eligibility receipt and foreground interruption. | Actual trace replay and negative fixtures; fail closed; no fake adoption. If no eligible descriptor route report NOT_EXERCISED. |
| A3-03 | Extend `PlanA2AutomaticRunner` and existing physical campaign tools with stable rendition, cold/warm reuse, exact arm cancellation/resume and one-factor acceptance. | Matched actual source, all failures, missing-scope rejection, partial export/restoration. Never mix APK identities or hidden playback; no routine repeat of full A2. |
| A3-04 | Instrument source stages, per-thread CPU/run queue, graphics/SurfaceFlinger/GPU, managed/native/graphics PSS/bytes; actual external visual witness. Reuse Perfetto/Simpleperf and existing diagnostics. | A/A observer cost, attribution matched to exact intervals; unknown stays unknown. Establish fresh 1175 OFF/MAP/TOWER/BOTH, phone + TV. |

### Phase 1 — native retained HUD (first demonstrable performance deliverable)

| ID | Exact current → intended owner and action | Test and go/no-go |
|---|---|---|
| A3-05 | LiveTiming/DriverTiming/RollingTimingIndex → long-lived compact Rust timing state; reuse compact_timing/replay positions. Unify map/tower derived state; no repeated full snapshots. | Exact event/UTC/seek/driver and rank parity, cold/warm cache parity, bounded memory, no stale epoch. Retain reference if mismatch. |
| A3-06 | TrackMap/native projection and geometry → persistent native circuit vertex/index model; upload on structural revision. | Pixel/geometry fixtures, resize/circuit change/overlap, no per-frame circuit rebuild. |
| A3-07 | NativeMapPoseCandidate → retained Rust pose slots and interpolation. Remove per-frame Kotlin packet/loop on candidate route. | Compare ordered commands/labels, stop/seek/discontinuity, fresh cadence and actual zero duplicate Kotlin pose work. |
| A3-08 | OverlayGlSprites/InstancedSprites/retained drawing → native GLES on leased Android surface. Reuse known shader/layout behavior plus glow. | Actual GLES frame/owner receipt, pixel/visual/thermal/PSS gates, no second draw owner or new video decoder. Keep qualified renderer fallback. |
| A3-09 | TowerTextWidthCache/HeaderTextCache and map labels → bounded native glyph/sprite resources; Cosmic Text vs Parley only as required, choose one. | Exact glyphs, font fallback/RTL/scale, atlas eviction and context loss; APK/CPU/PSS delta. No duplicate font/text resources. |
| A3-10 | DriverTiming/OverlayTowerSampler/TvTowerRow/region keys → native retained rank/dirty rows. Stable row identities and structural vs value invalidation. | P1-first, labels/flags/sectors, text/clock, resize, reorder, no unnecessary row rebuild, actual tower visual/cadence. |
| A3-11 | Overlay owners/HWUI/GLES → shared retained HUD service; compare one surface vs separate allowed surfaces. | Overlap/z-order/secure surface integration, layout/touch, graphics buffers and compositor work. Select independently on TV/phone. |
| A3-12 | OverlayHudScheduler and frame gates → one deadline-driven render scheduling interface, reused Swappy where qualified. Pause/hidden demand zero optional animation. | No idle churn, fresh frame gaps/cadence against same refresh, seek/replay sync, exact startup/retirement, no main thread blocking. |
| A3-13 | Existing GLES/native scene model → separately built wgpu Vulkan/GLES challenger only after residual attribution. | API/ABI/driver/features, shader correctness, warm/startup/CPU/GPU/PSS and thermal on actual Samsung and TCL. Reject if no net gain. No direct Vulkan/Vello migration absent demonstrated need. |

### Phase 2 — native engine, network, cache and startup

| ID | Exact proposed change / reuse | Test and gate |
|---|---|---|
| A3-14 | SelectionTransitionCoordinator/AppState/PlaybackWorkCoordinator → native session_core/channel and control policy authority. Platform effects remain adapter-owned. | Replay recorded intents with reorder/cancel/seek, exact one decision, actual platform receipt. Transfer per route only after parity; disable old reducer on accepted route. |
| A3-15 | ArchiveWorkAdmission + HevcArchiveVodSession demand → native demand_scheduler and lane_candidate; derive actual limits and mandatory/optional admission, bounded deadline and cancellation. | 1/4/8 concurrency, fifth-callable regression, pressure/timeout/no-wire and queue retirement. One authoritative admission policy, preserve real provider safety. |
| A3-16 | FiniteArchiveMetadataReuse + native metadata_index/fragment_storage → one validated lease/cache owner; exact expiry/scope/no-store, bounded resident bytes, lease retirement. | Actual cold/miss and warm/hit/avoided requests; stale/account/network rejection, concurrent borrow/release, pressure/failure tests. No durable DB absent justification. |
| A3-17 | F1HlsFeedCapture and picker warm preparation → shared scheduler-managed eligible warm inputs, source/calendar/replay generation, optional reserve. | Exact chosen feed consumes warmed playlist/init; negative stale and selection replacement; compare benefit minus speculative cost. No additional unauthorized sessions. |
| A3-18 | Existing progressive_network/media_delivery/native G and archive composition → verify eligible validated early media delivery on real clear route. | Exact first required bytes, prefix/complete parity, correct decoded picture/media position, retries/cancellation, no incomplete or incompatible output. Compare Standard, no promotion if no actual activation. |
| A3-19 | ArchiveCompositionStartup, FeedPlayer, output/handoff owners → shared session transaction with incumbent retained and unchanged source reuse. | 1→4, 4→8, 5→1 both overlays, equal-count replacement, quality-change layout only/compatible/incompatible, exact visual and audio continuity, restore on fault. |
| A3-20 | Native media_http with long-lived Tokio/Reqwest/Rustls and existing OkHttp/Cronet adapters under one demand policy. | Same request coverage and authorized inputs, actual HTTP versions, time to headers/first byte/tail, connection reuse, deadline/cancel, memory and mobile/TV. Stable fallback. No H3 assumption. |
| A3-21 | MediaMemoryAccounting/PitwallPlayerMemoryPolicy/Media3MemoryOwners/native arenas and graphics ownership → unified budget ledger; separate mandatory/speculative bytes and TV pressure policy. | PSS/managed/native/graphics, 20–60 min plateau, release and trim, no retained retired owners, no silent quality downgrade. Actual TV 2GB class low-memory fallback. |
| A3-22 | OriginRecoveryDataSource/Gate, NetworkRetryBudget/DefaultNetworkEpoch and native provider → one recovery classification and latest intent cancellation across routes. | Deterministic interruption/DNS/timeout/cancel/network switch and mobile recovery; no double retry or late publication; no stale auth reuse; distinguish cancellation from outages. |

### Phase 3 — player challenger (independent, conditional)

| ID | Proposed change | Test and gate |
|---|---|---|
| A3-23 | Split stage clocks in FeedPlayer/ArchiveCompositionStartup; provide identical eligible clear bytes and same hardware decoder comparison. | Separate availability vs orchestration vs codec vs correct display. No Media3 blame without measurement. |
| A3-24 | Isolated Rust player challenger through official NDK MediaCodec/native-window APIs, no extra production framework; existing G data source, clear pilot only. | Actual hardware codec/output, no additional decoder, bounded queue/thread/context retirement, matched quality. Keep Media3 unless meaningful repeatable benefit. |
| A3-25 | Audio/media clock/seek/speed/quality integration via actual platform/audio sink; compare existing Media3 AudioTrack vs qualified native official audio API only if needed. | A/V sync, audio programme, pause/resume, 1.5x, seek discontinuities, captions/audio timing and error recovery. Single clock. |
| A3-26 | Caption/radio and lifecycle/MediaSession services; thin Android adapter preserving foreground/background, hidden app and output retirement. | Audio/CC visible witness, controls, screen-off policy, rotation/external display/PiP and no leaks. |
| A3-27 | Official protected media/surface parity investigation only. Retain Android DRM/CDM and supported secure output; unsupported route stays existing platform path. | Correct supported authorized clear/protected routes and failure behavior, no insecure path/capture. A declined native player is valid disposition. |

### Phase 4 — general native UI and services (conditional by measurement)

| ID | Proposed change | Test and gate |
|---|---|---|
| A3-28 | Revisit current stable Slint Android baseline; test against matched Compose and current native viewer. Do not import both graphics stacks into shipping route before proof. | Same assets/font/rows/input/accessibility/DPAD/rotation/lifecycle, embedded player surface, APK/startup/PSS/cadence and TV compatibility. No promotion on idle demo alone. |
| A3-29 | Viewer chrome/layout controls native candidate if justified; retained Rust state publishes incremental results. Existing approved design, not copied commercial UI. | Touch/TV navigation, gestures, resize/free/snap/overlap, accessibility/IME, settings/labels, timing and UI performance. |
| A3-30 | Layout/preferences/backup model one authority; reuse current schema/migrations, Taffy only needed for general layout. Optional durable SQLite only measured justification. | Upgrade, old saved layouts, snapshot/rollback and data ownership, memory; no disk or UI recomposition hot path regressions. |
| A3-31 | Native UI platform bridge thin Android services for accessibility/input/IME/Keystore/permission/media controls and foldable behavior. | TalkBack/TV D-pad/focus, font scale, rotation/multiwindow and process recreation; retain platform screens if failed. |
| A3-32 | Existing Cast session, receiver timing/scene/relay and official Google SDK → native authoritative state integration; reuse existing protected/clear authorized routes. | GrandVisor/native receiver and Google Cast, timing epochs, audio/captions, receiver/route loss and recovery. No new capture or duplicate local media owner. |

### Phase 5 — integrate, qualify and ship only after future authorization

| ID | Proposed action | Test and gate |
|---|---|---|
| A3-33 | Disable duplicate accepted-route Kotlin computation/draw/admission/index; keep inactive exact fallback; retire redundant code only after full regression. | Source removal/switch manifest, actual zero duplicate work receipts, no hidden alternate active owner. |
| A3-34 | Samsung and actual TCL capability/backend/player/transport policy, independent profiles; review ABI/API/GPU/codec/DRM. | Safe per-device behavior, no silent quality loss, low-memory and secure path; no extrapolation from phone. |
| A3-35 | One-button short A/B screen and targeted confirmation; A/A observer cost, matched stable quality, activation and exact identity. | All pairs/attempts/export/restore; actual physical moving picture/scanout witness; no massive repeated user campaign. |
| A3-36 | Long race, thermal, memory/energy, fault recovery, live/replay, Cast, protected supported route and full product regression. | No new crash/ANR/stall or memory pressure regression, accepted actual output, cadence and controls. Physical TV and mobile separately. |
| A3-37 | Future build/release decision: exact-source fresh app/native, verify independent reusable unchanged tool/fixture inputs; focused gates then full regression; no official promotion without explicit acceptance. | Signed artifacts/source IDs, 4 ABI tests, measured CI time, no reuse of stale APK. User approval before release. |

### Revision 2 cross-cutting mandatory gates (apply to every migration)

| ID | Required owner/verification artifact | Acceptance |
|---|---|---|
| **A3-38** | Single authority manifest: responsibility, pre/post owner, messages/effects, active source path and fallback owner. | No dual authorities, exactly one accepted decision/resource owner. Platform validations not removed as duplication. |
| **A3-39** | JNI profiling: calls/sec by operation/thread, transferred bytes/sec, copied bytes/allocation, call/wait time and lock contention; hot path trace. | No per-driver/per-row/per-primitive calls; significant known overhead removed; no large per-frame reconstructed dataset or serialized JSON. |
| **A3-40** | Duplicate elimination receipt: exact old functions/queues/cache/draw path disabled or removed, real execution counters and negative reference-path test. | Actual candidate plus original work must not coexist in accepted production path; temporary shadow diagnostic not migration completion. |
| **A3-41** | End-to-end allocation/lease ledger including native, Java, decoder and GPU, per-owner caps, in-use borrow, retired generation. | No unaccounted/incorrectly shared or duplicate full allocations; bounded memory and prompt retirement under pressure. Avoid lock during callbacks. |
| **A3-42** | Dependency decision and footprint: purpose, eliminated code/work, selected stable pin, source license/MSRV/ABI and transitive/binary/PSS cost; matched experiment. | No dependency for a Rust percentage or generic trend. Reject redundant framework/runtime/font stack and unnecessary upgrade. |
| **A3-43** | Runtime evidence: requested vs actual route, exact candidate events, placement/renderer/decoder/source identity, fallback and unavailable counts. | Switch/library compile alone not proof. Unactivated/mismatched/no-store/unqualified explicitly not scored; all failures reported. |
| **A3-44** | Main-thread blocking, allocation, scheduling and run-queue profile with exact trace interval and stacks; compare A/A observer noise. | No synchronous native/network/retirement wait on UI, fix measured expensive operations, no unsupported attribution from sample alone. |
| **A3-45** | Lifecycle and failure matrix: channels/threads/JNI handles/surfaces/GPU/decoder/audio/lease lifecycle and cancellation/fault at every acquisition stage. | Correct generation/fallback, no stale effects, bounded resources, exactly-once retirement or explicit failed retirement accounting. |
| **A3-46** | Independent design and final active-route source review: Android/Kotlin/Java/Rust and C/C++/web receiver as applicable; exact file/range/commit receipts, gaps and tests. | No unreviewed critical ownership or safety boundary for promoted route, no fictitious full-tree claim. Confirm active code not scaffolding; verify contracts in actual compiled and physical path. |
| **A3-47** | Independent benefit/acceptance record with matched repeats, confidence/noise, CPU/GPU/PSS/startup, correctness, all feature parity, physical phone/TV and approved fallback. | Promote only useful, reproducible non-regressing improvement; keep better current owner otherwise. No migration percentage target. |

## 8. Benchmark and acceptance contract

### 8.1 Quantified targets (engineering objectives, not asserted outcomes)

CPU percent is process CPU / elapsed wall; 100%=one core. PSS includes the measured process and must be supplemented by native/managed/graphics categories, relevant service processes and actual system/GPU/SurfaceFlinger evidence. Do not compare app-only PSS to private idle memory of a different application. No GPU/TV baseline is currently qualified; establish before promising absolute ceilings.

| Matched workload BOTH overlays | A2 descriptive control | Initial target | Stretch objective |
|---|---:|---:|---:|
| 1 feed CPU | 138.01% | ≤110% | ≤90–100% |
| 4 feeds CPU | 153.82% | ≤130% | ≤110–120% |
| 8 feeds CPU | 150.71% | ≤130% | ≤115–125% |
| 1 feed PSS | 445.37 MiB | ≤400 MiB | ≤350 MiB |
| 4 feeds PSS | 529.26 MiB | ≤475 MiB | ≤425 MiB |
| 8 feeds PSS | 642.53 MiB | ≤575 MiB | ≤500 MiB |

These baselines are heterogeneous screened median references, not target-quality qualified comparisons. Re-establish using exact stable source cadences. Historical map incremental ~64.2 pp, tower ~15 pp; goal map ≤15–20 pp, tower ~5 pp or less, evaluated against actual same-build OFF/MAP/TOWER/BOTH. Historical combined cost is not additive. A2's four-feed native map screening suggested 13.17 pp improvement, not proof of full native renderer. If possible achieve less than target without sacrificing features. TV targets refined using actual available RAM/graphics/system workload, no assumed S22 equivalence.

| Physical behavior | Current internal reference (not physical) | Initial target | Stretch objective |
|---|---:|---:|---:|
| Single-feed restart | 832 ms control | <650 ms | <500 ms |
| 1→4 selection (screened, not verified warm) | 4410 ms | <2 s for truly prepared eligible feeds | ≤1 s |
| 1→8 selection (screened, not verified warm) | 4449 ms | <2.5 s for truly prepared eligible feeds | ~1 s where required bytes available |
| Warm replacement | New baseline needed | <1.5 s | <1 s |
| Seek | Count-specific | <800 ms where eligible | <500 ms |
| Existing-picture gap / new correct moving output | Physical baseline missing | Materially improve | No visible interruption for eligible compatible change |

Cold first access subject to actual network and available media; report it separately. Never fabricate instant playback from old picture, spinner removal, player READY or a codec callback. Report actual tap/intent to first correct moving picture, longest visible freeze, quality changes and exact decoder/texture/EGL/scanout distinction; verify audio and CC where relevant. Use actual physical independent witness through phone-friendly observation and, where available, external capture of permitted output or user-observed timing; no insecure protected-video capture. If no independent witness, physical verdict remains UNVERIFIED.

### 8.2 Controls and measurement validity

- Immutable control/candidate source and APK digest, device model/boot, app settings, authorized replay/content/anchor/source IDs, measured actual rendition/cadence, display geometry/refresh/brightness, network cohort, thermal, overlays, decoder/protection mode, speed, route. 1x and 1.5x, repeated cold/warm; source quality matched across arms, not assumed from requested quality. TV broadband vs authorized mobile hotspot recorded separately.
- Begin with A/A observer noise on same device, same APK and workload; measure observer overhead and avoid biased instrumentation of one arm. Preserve all ordered arms, including fallback, failed and unavailable. Balance AB/BA, use consistent rest/warm/cold policy. Screen 3 balanced pairs where practical; confirm shortlist with ≥6 balanced repeated pairs and extend if noise/variation remains; report each pair, median, spread/confidence and actual activation. Predefine material benefit for each checkpoint against observer noise (e.g. ≥10% relative CPU or material startup/visible-gap reduction as appropriate) and non-regression constraints. Never cherry-pick one short pair. For meaningful p95 collect sufficient independent attempts (target ≥100 for tail characterization; smaller screens report median/range and sample size, not unsupported p95). Endurance independent from microbench.
- Measure steady phase ≥60–120 s after actual rendition/cadence stabilized in confirmation. Short 12–20 s arms are screening only. Record normalized wall/CPU, PSS and peak native/managed/graphics bytes, memory release after retirement, frame cadence/fresh-map samples/gaps, Energy/thermal with device/battery state, real GPU/load/SurfaceFlinger/driver metrics where available; unavailable must stay unknown, not zero. Trace process/thread CPU/run queue, native symbols and managed stacks, exact owner and monotonic interval. Record JNI call histogram, transferred and copied bytes and allocation/wait cost; distinguish diagnostic overhead.
- Measure startup phases separately (selection, offer, metadata, first body, required tail, composition, preparation, actual first picture); record p50 and supported p95 from independent attempts, visible gap, buffer events, actual codec count and output identity. Never conflate warm vs cold, group time vs entire startup, decoder callback vs physical scanout. Validate real candidate and absence of replaced Kotlin computation/admission/drawing, with fallback counts and explicit scope; no benchmark success from a toggle.
- Mandatory regression: 1/4/8 and supported limits, 5→1 expansion tower/map continuously on, add/remove/replace, layout overlap/drag/resizing, stale selection/seek, pause/resume/speed, timing and audio/CC, direct/single/multiple modes, authorized clear/live/replay/protected routes, lifecycle background/rotation/memory pressure, network interruption/recovery, both Cast modes, DPAD/IME/accessibility. Do not sacrifice fidelity, latency, features or memory of compatibility paths to achieve headline CPU.
- Qualification gates are separate: source review and unit/ABI/integration tests, actual packaged APK activation, matched performance and independent physical acceptance. Green host tests or CI do not certify a physical device. Release/promotion requires all applicable device/route gates or a documented declined/disabled candidate.

### 8.3 Phone/TV-friendly campaign

No repeat of enormous all-factor matrices for each iteration. Keep existing Plan R transport and A2 single entry as controls; after approval add one clearly named A3 diagnostics entry appropriate to a phase. User starts authorized replay with specified setup, taps run, receives progress and explicit completed/partial/invalid/restore status. Save each arm atomically, seal summary and artifact identity; resume only exact eligible scope if implemented and safe, otherwise rerun missing matched pair on same APK. Do not automatically resume hidden/background playback. Export local JSON and redacted logs; no upload of authorization material.

| Stage | Budget | Contents |
|---|---|---|
| Fast smoke | 3–5 min | Candidate activation, decoder/geometry/audio, 5→1, add/replace, retire and restore. |
| HUD screening | 15–25 min | Same workload isolated native map, tower and combined vs control; selected backend/fallback only. |
| Media/startup screen | 15–25 min | Cold/warm and reuse, current/progressive, 1/4/8/seek/replacement; actual startup and visible gap. |
| Transport | ≤30 min | Only shortlist/unqualified relevant H1/H2/H3 comparisons; same demand/pipeline; separate network. |
| Focused confirmation | ≤30 min blocks | Repeat promising factors at longer windows and repeated readiness/picture observations; avoid repeating weak candidates. |
| Endurance | Separate authorized long race | Low-memory TV, mobile reliability, thermal/energy/PSS plateau and exact retirement, live/replay and Cast. |

Each screen prioritizes representative feed count before optional expansion, reserves safe retirement time and records missing work. Physical variation across Samsung and TCL requires separate measurements; mobile results do not imply Wi-Fi results or vice versa.

## 9. Promotion rubric and sequencing

First milestone: corrected evidence + native map and tower with retained state/resource ownership. In parallel after baseline and ownership design approval, eager media scheduling and progressive delivery work may progress on non-overlapping owners; integrate one factor at a time. No additional agents by default if not explicitly authorized; lead owns reconciliation, exact branch and tests. Report progress by actual completed/conditional/open checkpoints and evidence, not invented percentage. Keep user updated at requested intervals during approved implementation.

Second milestone: authoritative native session/cache/demand owner with demonstrated removal of duplicate Kotlin work and actual startup improvements. Third: isolated native player challenger, then optional current Slint/general native UI. Consolidated native viewer can ship independently of a declined native-player/full-UI experiment after approval and physical qualification. Do not block high-value HUD/media work on speculative framework migration.

| Decision | Evidence required |
|---|---|
| Advance phase | Prior gate complete, active implementation and fallback safe; checkpoint-local tests plus integrated regression. |
| Candidate behind diagnostic flag | Safe implementation with bounded scope; not promoted; actual runtime activation measured. |
| Default for specific device | Matched repeated meaningful improvement beyond noise, no product/quality/physical regressions, exact actual device and route qualification. |
| Decline alternative | No measurable net gain, excessive footprint, unsupported platform/TV/DRM/accessibility, or unacceptable risk. Keep better current stack. |
| Rollback | Identity/ownership/validation failure, worse latency/fidelity/stability/pressure or incomplete evidence. Disable failed candidate with exact old owner restored, preserve results. |

Estimates: Phase 0 moderate engineering effort, HUD and session/media consolidation high, native player and full UI very high and conditional, actual TV/phone confirmation dependent on owner access. No reliable calendar promise before implementation evidence. Target future APK delivery 15–20 minutes where practical through exact identity independent reuse; queue/CI toolchain and needed fresh source compilation may exceed target. Do not reuse old app APK to certify changed code. Dispatch only after authorized coding and local tests; qualification artifact not production release; no unsolicited builds or main merges. No production promotion while A3-38–47 applicable gates incomplete.

## 10. Risk register

| Risk | Concrete mitigation |
|---|---|
| More Rust without less work | Owner manifest, source removal list and active-work counters; negative reference path checks. |
| JNI roundtrip overhead | Coarse typed commands, retained state, measured call/byte/copy/wait counts. |
| Rust allocations/cache growth | Explicit lease ownership, bounded queues/arenas, pressure budgets, long-race plateau/release proof. |
| GPU driver/surface/TV constraints | GLES reference, actual backend/ABI/feature test, exact surface retirement; no unqualified Vulkan default. |
| Rewriting fast G stitcher | Reuse production verified core and tests; measured bottleneck is group acquisition. |
| Premature native player/Slint replacement | Isolated controlled challengers; retain working Media3/Compose/platform unless net win. |
| Preloading or H3 increases resource/tail cost | Foreground reserved lanes, validated scope, actual protocol/cancellation, direct controlled selection. |
| Benchmarks falsely claim activation | Exact identity, proof of actual work/absence of replaced work; explicit unqualified and fallback counts. |
| Visual fidelity/quality downgrade | Matched rendered resolution, source identities, cadence, independent moving-picture and audio/caption witness. |
| Main-thread stalls despite migration | Attribute actual thread CPU and scheduling, never synchronously block main, bounded concurrency and allocation tests. |
| Protected route compromised | Official Android DRM and secure output only; preserve authorization and platform policy; unsupported candidate disabled. |
| Accessibility/DPAD/foldable regressions | Retain platform integrations and explicit parity tests before UI migration. |
| Dependencies/CI cost | Stable pins, license/feature/MSRV/ABI/size review, independent exact reuse and bounded test workflows. |
| No TV or mobile evidence | Separate physical qualification; do not extrapolate Samsung Wi-Fi. |
| Partial campaign/foreground interruption | Preserve exact stop reason, arm results and safe retirement; no hidden work or fake restore. |

## 11. Final consolidated decision

A3 is **worth investigating and implementing after approval**, particularly native retained map/tower and consolidation of real media availability and ownership. High confidence in the relevance of these opportunities is not certainty of target CPU, RAM, GPU or playback values. A Rust-native renderer that genuinely eliminates duplicate state and draw work is a materially different experiment from A2's native scalar helper. Similarly, transferring actual scheduling/cache/session authority is distinct from maintaining permanent parallel models. The group-fetch evidence makes a wholesale rewrite of already efficient Rust stitching inappropriate. Replacing the full player or app UI is conditional, never a requirement for achieving a higher Rust percentage.

All 47 checkpoints are PROPOSED. Do not start implementation before the owner explicitly approves. This planning branch commit changes documentation only.
