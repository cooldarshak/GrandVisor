# A13 production route check after build 227

Build 227 predates this follow-up. The checks below distinguish source coverage from measurements. No live F1 device timings are inferred from these tests.

## Production dispatch

* AppState.requestCameraInputs is called from picker, replacement, Director detection and apply. dispatchSelectedInputs uses published windows for live or manifest ownership. Its clear archive branch rejects protected and handed-off playback. That rejection must remain in place.
* AppState.traceSelection computes the incoming mask before creating a diagnostic trace. A13 selection coverage resolves the requested labels and asks the current owner about both windows. Unknown means the owner or label could not be verified. Masks are indexed by incoming camera order. A cache inventory is not a receipt that playback consumed those bytes.
* A13Demand wakes an idle pool and prioritizes missing requested cameras for at most 700 ms. It does not delay submission, override a programme read or remove dependency checks. The setting controls rolling preparation. Existing demand acquisition remains available when it is off.
* CameraCoordinator.permitted allows ENTRY and REUSE in ordinary clear archive playback without a diagnostic trace. E6 is a sweep of entry phases. Production does not wait for a chosen test phase. The QUEUE flag alone grants no authority over a renderer.

## Owners on phone and TV

| Owner | Preparation and cut | Boundaries |
|---|---|---|
| Clear adaptive archive | warmA13Clear, pickerSupply, HevcArchiveVodSession.priorWindow and retainedSpliceInGroup, AdaptiveArchiveChunks.getPreferredQueueSize | Reuse an eligible prepared composition or rebuild it. Only replace unread media. Never retract codec input. |
| Protected archive and rolling DASH | warmA13Protected, runA13ProtectedPool, RollingSourceHistory, FeedPlayer.installQualifiedRollingReplacement | Require an installed, matching, unambiguous SAP and buffered target for candidate correction. Media3 and the CDM retain sample ownership. No clear byte splice. |
| Live | preparePublishedWindows and eligible DASH or native paired history with a current UTC clock | Manifest-only preparation gives no proof of resident media. Wait for published media when no safe entry exists. |
| GrandVisor Cast | warmA13Paired or sender relay, NativeComposedCastSession, PitwallReceiverActivity.queueReplayCut | Search the joint audio and video window. Reject submitted PCM. Receiver-only Director lanes can require final quality upfront. No private decoder access on a period handoff. |
| Google Cast | warmA13Relay on an owned finite HLS relay or eligible baked sender graph | Default receiver direct playback has no exposed cache, keyframe injection, unread queue or physical presentation receipt. Sender submission cannot establish any of them. |

A13 promotions use sampleCameraMotion and a13CheckPromotion. Preserve user choices and ownership, and check actual height before retrying. No second HEVC decoder is requested by the cache. AVC multi-decoder remains intentional.

## Remaining evidence

Run the 29-minute replay campaign with cache off and on, then exercise genuine manual and natural Director additions separately. Separate resident, joined and first-network reads. Require advancing output for every selected lane, continuous programme picture and audio, decoder counts at the owner and measured final quality. A13.12 checkpoints every ten samples. Restarted samples cannot be combined to count as a continuous minute. Report interrupted attempts and unsupported receivers separately. A sender timestamp, metadata hit, test pass or APK build is insufficient to certify sub-700 ms motion.
