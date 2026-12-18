# F1 TV R55.1.1 comparative APK investigation
2026-12-07. Supplement to PITWALL_PLAN_S_F1_TV_APK_REFERENCE_INVESTIGATION_2026-12-07.md and consolidated S-01–38 plan. Newly reuploaded exact APK opened successfully. No app code, settings or build changes from this review.
## Reproducibility
3.0.51.1 R55.1.1 build 30511004 SHA256 acb1c3362d879413a1c7604b0388942fee2f9660c19a6847c1fc2ed7df7552a8. Previous 3.0.49.4 build 30494002 SHA256 b5b277ad22a2751b10bfc96aaa961b5023b10bfdc4f86936d309ae80ee89c6dd. ZIP inventories, DEX string/type/class/method-reference tables, ARM64 ELF strings and Go embedded build metadata (go version -m), targeted F1 wrapper DEX invocation scan. No runtime traffic or timing test, no signature authenticity verification, no proprietary code or credential extraction/reuse.
|Item|Old|New|
|---|---:|---:|
|ZIP entries|3756|3766|
|DEX files|8|9|
|Defined DEX classes|47468|47921|
|Tiledmedia defined classes|2068|2222|
|Bitmovin defined classes|3782|3782|
|Media3 defined classes|3447|3447|
|OkHttp defined classes|390|390|
|libgojni ARM64 MiB|18.09|19.35|
|ClearVR renderer ARM64 MiB|2.91|2.93|
|Go toolchain|1.23.2|1.25.12|
|golang.org/x/net|v0.24.0|v0.24.0|
## Networking
Native TiledmediaCore Go client uses symbols for HTTP interface initialization, direct requests, retries, host network-interface selection, connection reset, bandwidth estimation, cancellation by playout state/tile and noncritical request cancellation. New observed symbol httpInterface.newClient. Go net/http and x/net/http2 implementations present. Both APKs contain one HTTP/3 support-check string; neither has quic-go dependency or matching string. This does not rule out platform/provider QUIC. Media3 CronetDataSource, CronetEngineWrapper and Android HttpEngineDataSource adapters present; no defined org/chromium/net classes and no standalone libcronet in these archives. Correct previous shorthand: adapter presence is not complete bundled Cronet engine or active protocol proof. No negotiated protocol or request mix inferred. OkHttp remains bundled. F1 wrapper DEX scan confirms calls into TiledmediaPlayer play/seek, content getFeed/getFeeds, view active quality and configuration; not proof that every SDK feature is invoked. No TLS interception or proprietary endpoints.
## Significant new evidence: segment-part support
New native symbol names absent from previous string extraction: hlsSubStream.getNumPartsForSegment, hasSegmentPart, incrementNumPartsForSegment, setContentTimeAtStartForSegmentPart, filenameForSegmentPart, clearVRCoreConfiguration.initialPlayoutBuffer, tmm3u8.encodeBuffer.writeIDRAltMap/writeIDRAltPart, coreRun.checkFeedLayoutContentItemsSupported. New DEX references clearvrcore.MSEAction.getIndependentSegment/setIndependentSegment. INDEPENDENT=YES marker newly present. Both old/new contain EXT-X-PART, EXT-X-PART-INF, EXT-X-SERVER-CONTROL, CAN-BLOCK-RELOAD, native processStreamingHLSBody, processProgressiveMP4Response, processTileDataResponseWithPart, and alternative-feed preload interface. Thus partial processing not wholly new; latest exposes additional part tracking, independent-boundary and buffer controls. Symbol absence from older scan does not prove feature absence. No proof that F1 service provides parts/alternate IDR to every entitlement, that native progressive MP4 means progressive HEVC composition, or that independent unit meets combined-output validation.
## Persistent player and random-access
Both contain CorePlayer.HasScheduledSetFeedLayout, desiredSetFeedLayout, setFeedLayout, switchContentInternal; playoutState.prefetchContent, prepareForPlayback, addDeepCopyOfPlayoutFeedState, scheduleAllRequests, assignBandwidth, areBundlesABRAligned, isReadyToStart; frameState.performDecoderPartitionSwitchIfNeeded; per-feed timeline/request/buffer tracking, HEVC slice rewriting, alternate-IDR timeline functions findClosestIDRAltSegment/findFeasibleIDRAltSegment/isIDRAltDownloadFeasible, and separate audio/subtitle availability checks. SDK capability evidence, not recovered proprietary algorithm or exact F1 runtime configuration. Alternate random-access metadata may be a major reason for rapid feed addition if supplied by authorized service; must inspect actual manifests and RAP alignment, never fabricate alternate IDR or loosen DRM/HEVC validation.
## Plan S refinements (proposed, no additional implementation authorization)
1. S-37 move capability discovery ahead of S-06/S-07 implementation: inspect authorized playlists and actual fragments for declared HLS parts, independent boundaries, alignment and available random-access metadata; distinguish service availability from APK capability.
2. S-06/S-07 distinguish network prefix processing, partial valid composed output publication, independent decoding, and end-to-end correct new presentation. Existing complete-EOF proof is not early publication. Only publish independently proven, aligned samples/containers under applicable DRM ownership; safe fallback when unavailable.
3. S-25/S-27/S-11 use scheduled exact handoff, preserve old moving playback and unchanged feed state; compatible player/decoder reuse only, no second decoder in single mode. Existing initial local finite fix not yet verified.
4. S-05/S-34 preload bounded likely alternate feeds and matching init/RAP, not indiscriminate full streams. Cache eligibility, deadlines and speculative waste metrics.
5. S-14/S-15/S-30/S-36 unified per-feed request priority, bandwidth estimation, cancellation and startup/steady buffer regimes. Keep selected audio/captions, exact manually selected quality and low-RAM budget.
6. S-01/S-02/S-03/S-18 retain compatible HTTP clients, actual protocol qualification, safe capability probing/backoff; do not force H3 or switch to Go merely because official core uses Go.
7. S-20/S-29 measure input→correct new presentation and continuity; no claims about F1 latency from static inspection.
8. S-26 retain already-parsed static manifest optimization; measure remaining Media3 scheduling gap before architectural changes.
9. S-22/S-35/S-38 independent phone/TV/cast/protected/live qualification; no proprietary SDK/code reuse. Current 38 IDs sufficient; proposed internal prioritization refinement, not new IDs or new coding permission.
At 25 Mbps, observed prior full-group 7.70/14.43 MB download floors ~2464/4618ms; hypothetical 0.5/1MB useful unit 160/320ms (not measured official part sizes). Actual throughput, synchronization and codec constraints apply. Retain Architecture G Rust/Media3 and existing feature guarantees. Latest APK authenticity and actual active transport, real partial delivery, codec reuse, startup latency and backend packaging remain unverified by static scan.
