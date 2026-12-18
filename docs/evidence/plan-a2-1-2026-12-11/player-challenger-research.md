# A2.1 native player challenger — upstream screening, 2026-12-11

Owner approved isolated Media3 vs Rust challenger research. GitHub repository metadata and main README of each supplied project retrieved directly via GitHub API on 2026-12-11; no repository cloned, code copied or dependency added. README claims are not integration tests.

| Source | Actual scope / decision |
|---|---|
| https://github.com/GStreamer/gstreamer-rs | Rust bindings, requires separately installed GStreamer and plugins; plausible full pipeline but ABI, plugin size, licensing and Android decoder/surface integration require new qualification. Secondary option. |
| https://github.com/zvuk/kithara | Audio engine (progressive HTTP, HLS VOD, PCM, cache, Android MediaCodec audio). Useful audio/cache reference, not a demonstrated video replacement. README MIT/Apache-2.0. |
| https://github.com/lumina-video/lumina-video | Hardware video SDK, experimental Android one GPU hop. Android Flutter integration explicitly ExoPlayer; standalone Rust Android path needs separate inspection. Not evidence of an independent Android decoder replacement. |
| https://github.com/alhazen-rs/alhazen-core | Emerging native HLS audio/video engine, DASH recognized but not playable, subtitle and low-latency HLS gaps. Listed hardware backends Windows/macOS; Android hardware support not established. |
| https://github.com/rust-mobile/ndk | Thin official Android NDK bindings; preferred first isolated challenger using supported AMediaExtractor/AMediaCodec/ANativeWindow APIs with synthetic local clear media only. No duplicate decoder, no arbitrary streaming URLs, no protected-content adaptation. |
| https://github.com/kohsine/libmpv2-rs | Rust abstraction of libmpv, LGPL-2.1 metadata; requires actual native libmpv distribution and qualification. Defer to avoid new runtime stack. |
| https://github.com/rdkcentral/aamp | Native GStreamer adaptive pipeline architecture, useful reference for tune/ABR scheduling only, not a drop-in Android player. |

## Stage gates

1. Isolated synthetic clear local video-only fixture (same file, same surface, speed, dimensions, actual codec MIME, alternating balanced order, sequential decoder ownership and release). Measure startup, rendered/released counters and time; physical scanout remains unknown without witness. No claim of audio or streaming parity.
2. Extend only after successful phone and TV evidence to eligible authorized clear playback and exact current source ownership. Preserve platform Media3 and secure DRM routes; this research is not a mandate to replace them. No changes to content authorization.
3. Full audio/caption/seek/speed/clock/lifecycle parity before any product migration; measure resource and startup tail on same device. No new runtime or product default merely due to language. Reject if no meaningful benefit.
