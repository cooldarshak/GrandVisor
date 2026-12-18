# Plan R — seven real-playback transport candidates (2026-12-09)

Baseline Build 1153, source a60d9127. Physical four-feed test 587493493 measured Rust H1/H2; requested Cronet H3 actually negotiated H2; strict Rust H3 had four timeouts and zero bytes. This establishes a failure, not whether CDN support, UDP routing or client negotiation caused it.

## Implementation
- Real-playback automatic comparison and manual profile list include explicit Cronet H2 (QUIC disabled) and Cronet H3; the controlled Plan V comparison uses the same distinct profiles. Seven transport arms plus Standard and the pre-existing nontransport experiments. Native Cronet provider only, exact trial ownership; fallback or wrong protocol does not qualify.
- Pin reqwest 0.13.2, existing Tokio 1.48 and Rustls, explicit Android system roots via tls_certs_only (no custom verifier or relaxed trust), strict version check on native response. QUIC idle timeout bounded to eight seconds; existing interruptible Tokio loading and scoped pooled client maintained. Unsupported H3 is a failed candidate, not a successful H2 fallback or a reason to change normal playback.
- Export peak concurrent requests, Cronet finished-request socket reuse samples, native registry admissions, peak reserved sessions, largest accepted response chunk, delivered bytes and limits. Rust TCP connector attempts are observed, not socket identities. QUIC actual connection reuse is not exposed by reqwest and is explicitly unmeasured. Client-lifetime/native registry measurements are not total transport or socket memory. Preserve existing request status and failure/cancellation evidence.
- Export counters before the controlled comparison retires its provider. Preserve safe source ownership, network/auth scope, request limits, proxy eligibility, validated TLS and all production default behavior.
- Synthetic fixture now uses locked reqwest 0.13.2 and exclusive fixture CA. No content or entitlement requests are used by the fixture.

## Test evidence
- Synthetic host TLS/QUIC fixture, one sample per cell, 36 cells (three protocols, two conditions, cold/warm, 1/2/4 concurrent ranges): all verified actual server/client protocol, declared lengths and SHA256. This is not Android or CDN performance evidence.
- Native host library suite 142 passed, Android NDK check for arm64-v8a, armeabi-v7a, x86 and x86_64 passed.
- Python Plan R harness 5, production wiring 96 and Plan V phone APK contract 4 passed.
- Android compilation and targeted JVM tests passed (22 tests, 0 failures); instrumentation sources compiled. JNI regression extended to check request counters and release on retirement, and included in the signed candidate gate (17 tests instead of 16). Actual device execution remains the APK/physical gate.

## Physical validation
Run Layout > Diagnostics > Plan R real playback benchmarks > Compare media transports, Standard pipeline, all seven arms, same replay/quality at 1 and 4 feeds, initially cool device. Save all checkpoints. Run separately on Wi-Fi and mobile data. Actual protocol, completed requests, cold/warm timing, CPU, buffering, peak concurrency and native counters must be analyzed alongside route/thermal/network qualification. No network-specific fix or transport winner is claimed from a synthetic test.
