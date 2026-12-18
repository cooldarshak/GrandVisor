# Build 1180 targeted follow-up
The earlier audit scanned 103 files and parsed 1,533,839 lines. This implementation follows actual source boundaries rather than rerunning that audit.

## Single-feed comparison eligibility
194889665 selection-shadow: candidate display mode 10 / 60.000004 Hz throughout, control changes to mode 8 / 120.00001 Hz in final two system samples. 194940229 map-pose: control mode 10 / 60 Hz throughout; candidate changes to mode 8 / 120 Hz in final sample. Both have exact DIRECT_REPLAY/DIRECT_SURFACE_VIEW, display 0, 1920x1080, stable thermal status 3, geometry PASS and comparable position progression. Existing scope gate correctly refuses to score. Do not weaken it, force device display settings or report a candidate regression. Add precise mismatch receipts and allow separately guarded repeat.

## Descriptor activation
194570776 candidate produced 3 DESCRIPTOR_NOT_ELIGIBLE, 0 eligible/created. 194631578 candidate produced 7 not eligible, 0 eligible/created. Current makeFeed requires an actual retained finite clear composed host via deferOrdinaryClearSource, which depends on singleDecoderSceneActive, no rolling/protected licence, known protocol and installed archive session. The benchmark incorrectly enters the candidate from one direct feed; no installed composed host is possible. Match both arms on an initial two-feed composition before requesting expansion. Continue to reject licensed/unknown/unsupported sources and report exact reason rather than weakening eligibility.

## Crash
Confirmed preflight no common 1080p HEVC, direct fallback, 60s transition timeout then ART abort. Expected selection failure now has value-returning decision path with exact error revision and terminal/fallback settlement; no StageTimeout thrown across automatic selection coroutine's finally. Actual device reproduction and exact failure handling on other diagnostic actions remain separate.

## Pilot
No pilot process logs are present in supplied build 1180 attachments. Standalone synthetic worker now runs in dedicated own-app process; launcher stays outside, watchdog can terminate its own worker on deadline and preserve atomic partial report. Rust records native extractor/codec stages independent of Java continuation. No production player switch.

## Renderer factor direction
The audit's shorthand “offscreen tower rows +11.28pp” is directionally ambiguous. Actual A2RendererPair.ROW_OFFSCREEN is reference index 0 (rowOffscreen=true) versus candidate index 3 (false, a2-hwui-no-row-offscreen). Disabling the per-row layer was slower on this measured workload, so retaining the existing layer is the conservative decision; do not promote no-offscreen on this result. Instancing is compared over atlas enabled (1→2), while atlas is 0→1. Neither demonstrates combined benefit against original reference without a separate matched pair.
