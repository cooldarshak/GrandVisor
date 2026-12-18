# GrandVisor MultiView architecture and case study

**Product question.** Can a viewer keep the race, commentary, onboards, and timing on the same screen while changing cameras on devices with limited decoder capacity? The user cares about how quickly the correct picture moves, whether the race keeps playing, and whether the layout responds to their input.

**Engineering approach.** For compatible feeds, GrandVisor prepares one compressed HEVC picture containing the selected views. One hardware video decoder produces that picture. The renderer displays each camera's region in its own window. Playback stays under Android Media3, including the programme audio and available caption tracks for the eligible archive route.

## What F1 TV and Tiledmedia disclose

Formula 1's Premium support page lists MultiView on Android phones and tablets and lists Android TV separately without MultiView. Tiledmedia's write-up about F1 TV Premium points to a Formula 1 and AWS presentation on the service's single-player approach. Tiledmedia's solution overview describes coordinated feed encoding into selectable representations and client-side retrieval, composition and display using one decoder. These are public product and architecture disclosures. They give no version-by-version decoder trace or private Android APK implementation to compare against. [F1 TV Premium device matrix](https://f1help.formula1.com/article/F1TV-Premium) · [F1 TV and AWS technical presentation](https://www.tiledmedia.com/news/why-f1-tv-opted-for-single-player-multiview) · [Tiledmedia solution overview](https://www.tiledmedia.com/news/tiledmedias-new-multiview-solution)

| Decision | F1 TV Premium and Tiledmedia, publicly documented | GrandVisor, verified in this repository |
| --- | --- | --- |
| Playback model | Formula 1 describes using single-player MultiView. Tiledmedia describes one video decoder for its solution. | An eligible Media3 route feeds one composed video track into one hardware video decoder. Audio and captions are separate tracks where available. |
| Source control | The service can prepare representations for its own delivery system. Tiledmedia describes the client requesting the streams and resolutions it needs. | GrandVisor consumes feeds already authorized for the signed-in account. It checks the actual codecs, timing, geometry and device support before composing. |
| Composition | Tiledmedia describes client-side personalization through its SDK. The exact manifests, tile mapping and fallback rules in a particular Android APK remain unverified. | Kotlin coordinates playback and resource ownership. Rust and Kotlin process compatible HEVC/CMAF inputs and preserve the mapping between compressed cells and on-screen camera windows. |
| Camera changes | The vendor describes synchronized feeds and continuous audio. | Layout-only changes can reuse the installed picture. Eligible replacements may preserve the programme tracks and change video at a verified unread boundary. |
| Coverage and cadence | Formula 1 publishes its own platform and subscription support matrix. | GrandVisor targets phones, tablets, foldables and Android TV. Session data, entitlement, source format, decoder capacity and device behaviour determine which routes can run. |
| Evidence | Vendor descriptions establish the product design. They provide no same-device timings for this comparison. | The repository records regressions and successful checks separately. There is no controlled performance comparison with the official app. |

GrandVisor has no dependency on the Tiledmedia SDK. Its HEVC work includes an attributed MIT-licensed reference from an independent Tizen implementation, plus GrandVisor's Media3 integration, validation, native processing, layout, and diagnostics. [Stitching reference review](HEVC_STITCHING_REFERENCE_REVIEW.md) · [Third-party notices](../THIRD_PARTY_NOTICES)

## One player, one video decoder, multiple windows

A **player** owns playback state and scheduling. A **video decoder** turns a compressed video track into frames. A window is a region the renderer displays. Multiple visible windows can come from one decoded picture.

This diagram follows the compatible local archive route. Live, protected, Cast, and independently decoded sessions have separate policies.

```mermaid
flowchart TB
    A["Authorized race broadcast and onboards"] --> B["Validate compatible HEVC fragments and align the timeline"]
    B --> C["Compose compressed tile slices into one HEVC track"]
    C --> D["Expose the track to Media3 through a local DASH source"]
    E["Programme audio and captions when available"] --> F["One Media3 playback graph"]
    D --> F
    F --> G["One hardware video decoder"]
    F --> H["Selected programme audio"]
    G --> I["One decoded video picture with mapped camera regions"]
    I --> J["GPU crops and positions each camera window"]
    K["Timing feed, track map, and captions"] --> J
    J --> L["MultiView on screen"]
    classDef brand fill:#031035,color:#FAF6EF,stroke:#E43A40
    class C,F,G,L brand
```

1. **Authorize and align.** Load the requested feeds using the signed-in session. Match compatible segments and sample timing, and validate random-access starts, codec parameters, and source geometry. Device decoder limits and available renditions matter because one composed picture can be larger than one camera image. [Archive session](../app/src/main/java/app/grandvisor/tiled/HevcArchiveVodSession.kt)
2. **Assemble the compressed picture.** For supported inputs, rewrite the HEVC parameter sets and slice addressing for the combined coded picture, then package output samples as CMAF. This avoids independently decoding each camera and re-encoding a composite video in the local rendering path. The camera-to-region mapping ties each view to its rectangle. [Clear atlas](../native/architecture-g/src/clear_atlas.rs) · [CMAF writer](../native/architecture-g/src/clear_cmaf.rs) · [Android composer](../app/src/main/java/app/grandvisor/tiled/HevcClearCmafGridComposer.kt)
3. **Play and render.** Feed the archive video through a locally provided DASH source. Media3 merges the video with the selected programme media and available subtitle sources. The scene renderer maps camera regions onto the user layout. Timing and map rendering are separate from compressed video composition. [Media3 wiring](../app/src/main/java/app/grandvisor/FeedPlayer.kt) · [Scene renderer](../app/src/main/java/app/grandvisor/scene/SingleDecoderSceneView.kt)
4. **Enforce compatibility.** Unsupported inputs, alignment failures and device limits can make composition unavailable. Users can choose **Multiple decoders** for independent playback. Protected routes have their own authorization, DRM and secure-output requirements. [Decoder and Cast compatibility](SINGLE_DECODER_LAYOUTS_AND_CAST.md)

**Trade-off.** A smaller decoder count can avoid per-feed decoder overhead. The combined track still costs bandwidth, composition time, decoded pixels, memory, and GPU work. Larger atlases and additional feeds can run into hardware and thermal limits. A one-decoder design alone establishes no universal speed or power advantage.

## What happens when a camera changes

The fast path applies when the requested regions are already available and the existing graph and layout can be safely projected. An addition that needs new media must pass preparation and queue checks before GrandVisor can show the replacement.

```mermaid
flowchart TB
    A["Viewer applies a camera change"] --> B["Acknowledge the selection"]
    B --> C{"Can the installed picture serve the requested layout?"}
    C -->|Yes| D["Project the existing decoded regions"]
    D --> E["Show the updated layout"]
    C -->|No| F["Prepare authorized input for a candidate boundary"]
    F --> G{"Compatible unread boundary and matching camera timing?"}
    G -->|Yes| H["Claim the boundary and replace unread video"]
    H --> I["Observe the expected output frame"]
    I --> J["Publish the new camera mapping"]
    G -->|No| K["Keep the current playback while safe or report the failure"]
    classDef brand fill:#031035,color:#FAF6EF,stroke:#E43A40
    class B,D,H,J brand
```

- **Retained-feed changes.** Removing or restoring an already decoded camera can be a layout change. Bounded undo windows keep eligible hidden feeds only while buffer and thermal checks permit. The updated layout and the later retirement of the hidden source are separate outcomes. [Retained projection](../app/src/main/java/app/grandvisor/RetainedArchiveProjection.kt)
- **New compressed video.** A cached parent segment can still be waiting behind the Media3 queue. GrandVisor indexes independently decodable portions of eligible segments, preserves the valid prefix already committed to playback, and switches at an exact, unread boundary. Mismatched or unsupported cuts cannot claim that transition. [Chunk queue](../app/src/main/java/app/grandvisor/tiled/AdaptiveArchiveChunks.kt) · [Boundary ownership](../app/src/main/java/app/grandvisor/tiled/ArchiveVideoSplice.kt)
- **Playback continuity.** On the compatible splice path, programme audio and captions must still match. A receipt from the expected replacement boundary is needed before publishing the new mapping. Late work can move forward within a bounded retry window. [Camera preparation](../app/src/main/java/app/grandvisor/tiled/ArchiveCameraChange.kt)

## Measurement and decisions

```mermaid
flowchart LR
    A["Touch-down or remote input when measured"] --> B["Handler accepts the request"]
    B --> C["First visible acknowledgement"]
    C --> D["First correct advancing camera"]
    B --> E["Preparation, queue, and decoder receipts"]
    E --> D
    D --> F["Separate resource retirement and continuity checks"]
    classDef brand fill:#031035,color:#FAF6EF,stroke:#E43A40
    class B,C,D brand
```

The instrumentation uses a shared operation ID to correlate the stages. A scripted action can report UI submission, decoder callbacks and EGL output. Physical touch and visible scanout need their own evidence. Track feed restoration, cold additions, continuity, and retirement separately to avoid mistaking a quick UI response for a quick camera switch. [A4 measurement contract and release gates](GRANDVISOR_PLAN_A4.md)

| Observation from the S22 Ultra replay tests | Decision it informed |
| --- | --- |
| Two #1233 scripted runs each met 14 of 20 internal timing limits. Retained camera replacement reached advancing EGL output in 32–41 ms. | Preserve the fast path for cameras already present in the decoded picture. |
| A #1234 replay met 12 of 20 limits. Restoring eight cameras reached 70 ms in that run, while a replacement still took 3,783 ms. | Investigate queue ownership and deadline handling. Keep cold and retained actions separate. The replay positions and thermal conditions varied across runs. |
| The migrated signed build passed focused Android regressions and checked the package ID, signer, version code and native ABIs. | Treat build checks and playback qualification as separate gates. Repeat matched phone and TV runs before closing A4-01. |

These results describe specific builds and replay conditions. The camera timings are advancing EGL submissions. Physical screen timing, all supported devices, and parity with F1 TV remain unverified. [Benchmark records and remaining work](GRANDVISOR_PLAN_A4.md)

## Project work demonstrated

| Skill | Evidence in GrandVisor |
| --- | --- |
| **Product analysis** | Convert a viewer's request for faster switching into distinct metrics for response, motion, continuity and resource retirement. |
| **Comparative research** | Compare vendor disclosures with verified local implementation and mark where public evidence stops. |
| **Technical delivery** | Integrate native media processing with Kotlin, Media3 and the renderer, then cover the transition with regression fixtures and a signed Android build. |
| **Quality and release decisions** | Separate device evidence from CI checks, document regressions, and keep explicit acceptance criteria open until they are met. |

This case study documents a software and product-analysis project. Optional team-radio transcription uses Android's speech service where supported. The playback pipeline above is codec, scheduling, and rendering work.
