# GrandVisor A3.1 Build 2446 device audit

The Galaxy S22 Ultra export for run `650869656` matches signed APK 1.0.2446, built from `2461e01686352ff228fd9276c65251c481b91543` in GitHub Actions run 1223. Both ZIPs passed integrity checks and both terminal receipts match the benchmark archive and package. The benchmark finished and notified the viewer in **329.552 s** of its 600 s budget. It restored settings, stopped its own replay and recorded zero observed playback, HUD and cache owners after cleanup. The combined run result remains **Partial**. Signed Build 2446 (prior repository actions/runs/49838103140/artifacts/17018349153)

The review covered 59,094 line positions and 28,837 distinct records across the two loose logs and two embedded log copies. The focused campaign used the clear Abu Dhabi replay at 1× on validated Wi-Fi. A separate title was opened outside the benchmark. The export does not exercise sustained Imola playback, protected playback, or Android TV.

| Check | Build 2446 evidence |
| --- | --- |
| Continuity | **27/29 verified, 0/2 rounds qualified.** Round 0 verified 16/17 and round 1 verified 11/12. All 29 ran in order and all 51 scheduled actions returned ready. Build 2442 verified 26/29. Build 2440's 29/29 retains its original package identity. |
| Metadata reuse | **0/1 qualified.** Each arm recorded 28 playlist responses without an explicit usable freshness lifetime. The candidate recorded 36 native index misses, zero hits and zero fallbacks. Controlled cache reuse retains its fixture proof. Actual provider reuse remains open. |
| Camera motion | Median added-feed EGL submission was **5.676 s**, compared with 11.393 s on Build 2442. All 29 comparable codec callbacks tracked the selected sample's distance from the pre-action clock within 147 ms. Median media distance was 5.689 s. This is a same-code device observation. Camera arrival remains above the plan's targets. |
| Rapid seek | Both seeks recovered advancing internal motion. They took **1.349 s and 1.575 s** from dispatch, above the 800 ms target. |
| Ownership | The exact packaged JNI anchors and supplied route receipts reconcile with zero audit findings. The run consumed 26 native map poses, 25 native tower rankings and one metadata mutation. The observed selection, control and seek receipts used reference paths. No new native acceptance was proved for those paths. |
| Physical or sustained acceptance | No correlated physical touch-down, handler acceptance, visible acknowledgement or first new-feed presentation was supplied. Acoustic continuity, matched resources, Android TV and protected playback stay open. |

## Post-seek continuity

The two windows left unverified immediately followed `A22_SEEK_AFTER_REPLACE` actions. The seek readiness check had already returned before the audio position-start callback. Each window recorded an extra position-start callback while its existing programme, sink owner, written bytes and clock advanced. Neither window recorded an additional pause, flush, track replacement, underrun or sink error. The callback's exact origin and the acoustic result remain unverified in this export.

Action `650869656:28` also lacked the pre-command swap receipts for both retained cameras. The post-command atlas matched and had advancing submissions. The missing old-frame evidence leaves the retention interval unverified. Action `650869656:41` retained its video proof and failed the audio check alone. In both cases the evidence points to the boundary between measuring seek recovery and measuring an independent switch.

The benchmark now waits for a post-seek audio start and same-sink progression after its deliberate replacement rewind. It also allows more time to observe a matched swap from the incumbent before dispatch. The new pre-command wait is bounded, separately recorded and excluded from the switch timer. Missing recovery evidence still prevents the window from qualifying. The original audio, frame, owner and timing thresholds remain enforced. This change is scoped to the benchmark and needs its own device evidence.

## Additional observations

- The distinct logs contain 457 zero-wait dequeue messages, 174 queue aggregate markers and 1,953 producer-slot ownership warnings. All 51 action intervals report zero timed dequeues. Nine posts to retired Android handlers remain, including four Media3 audio-session updates. Four AudioTrack timestamp corrections were logged. These counts describe observed log records across multiple stages. The app's benchmark counters have their own capture scope.
- The network snapshot recorded 1,648 completed requests, 64 interruptions and 20 cancellations. Two requests remained in flight at that snapshot. The terminal cleanup registries were zero. The campaign recorded no terminal startup error, fatal exception or ANR.
- The adaptive canvas, exact rendition and terminal subchecks passed. The six historical short pairs keep their original receipt identities. Full active checkpoint acceptance is still open, with A3.1-09 on hold. [Checkpoint ledger](PLAN_A3_1_CODING_STATUS.json)
