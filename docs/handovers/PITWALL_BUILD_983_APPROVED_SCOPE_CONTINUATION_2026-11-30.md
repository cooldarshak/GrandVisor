# Pitwall Build 983 handover for a new chat

Continue from the consolidated Build 983 plan in `cooldarshak/the predecessor project` on `feature/architecture-g-rust-stitching`. Use the plan as the source of truth for **B972-01 through B972-13 and R4-01 through R4-08**.

## Read first

1. Read the entire [Build 983 research and implementation plan](../PITWALL_BUILD_983_RESEARCH_AND_IMPLEMENTATION_PLAN_2026-11-30.md), originally committed in 7aa5b62 (prior repository commit/7aa5b62d50ed074cbf235f04caee9fea9267379e), including its closure ledger, raw artifact links and decision gates.
2. Read the applicable sections of the [performance master plan](../PITWALL_PERFORMANCE_AUDIT_PLAN.md) and the [Build 983 research handover](PITWALL_BUILD_983_RESEARCH_AND_PERFORMANCE_CONTINUATION_2026-11-30.md). Check the relevant source, tests and artifacts for any item you pick up.
3. Verify live feature HEAD and CI before changing anything. The last verified green development run was Build 983 (prior repository actions/runs/46417279046), tested at `2e8df08a41663b810876eaf2734ae015b02ae550`. The research plan and this handover are documentation commits. The observed main ref was `59684f7ecfc0f61334c784cf9a3355a5b7de36ec`, with Build 972 as its application baseline. Leave main untouched.

## Approval and first response

This handover carries forward the proposal. It grants no implementation approval. If the user explicitly approves some or all of the plan in the new chat, act within that scope. Otherwise, report the verified baseline, the proposed first changes and what awaits approval. Continue from the existing research and reopen only findings affected by fresh evidence. Treat CI workflow runs, production renderer changes, release publication and custom Cast receiver deployment according to the approval and acceptance gates in the plan.

## Order once approved

- **Fix the proof first.** Keep the existing 25 fps smoke test. Add the verified 50 fps workload with source rate, production clock correlation and separate codec callback, texture latch, fresh EGL submission and actual presentation counters where available. Include a production timing-data case. Prove the minified test APK loads and exercises Pitwall Rust on each supported ABI covered by the plan.
- **Correct baked Cast segment retention independently.** Build 983 makes one-second segments unavailable around eight seconds after removal, versus twenty-one seconds required in the modeled HLS case. Test the full promised URI lifetime, new and Range readers, variable durations, bounded memory/storage, and teardown. Measure receiver stalls separately.
- **Reduce map work and then compare renderers.** Reuse Track drawing and motion preparation, preserve Edge projection reuse, remove redundant Pit Circle scans and formatting, and update only changed visible tower rows. Compare Compose/Compose, Native/Native, GLES/GLES and both Compose/Native mixes. Isolate the map change with matched tests at 1× and 1.5× across Track, Edge and Pit Circle. The Native tower result is a reason to test the hybrid. Keep the production default unless the full comparison earns a change.
- **Close the remaining ledger from evidence.** Apply the plan to replay coverage and seeks, archive startup, video surface lifecycle, memory ownership, ANR and retry behavior, and both Cast paths. Keep conditional changes tied to their stated triggers. Deliver approved work as one consolidated batch with independently reversible changes.

## Verification and constraints

Use Build 983 as the control, preserve the mandatory host and emulator gates including constrained 32-bit Android 12 TV, and record exact-SHA results. Compare video throughput, cadence, buffering, audio and peak/settled memory under matched workloads. Keep callback, submission and screen presentation measurements distinct. Apply the plan's proposed physical targets of map CPU P95 ≤4 ms, tower dirty-row CPU P95 ≤2 ms and receiver clock error P95 ≤300 ms. Record unsupported measurements explicitly.

Preserve Architecture G, legitimate F1 TV entitlement, Widevine including the TCL software DRM path, captions, commentary, per-feed quality, both decoder modes, map and tower interactions and both Cast options. Add no SignalR features. The provided screenshots and clips are visual references. The user works from a phone and can test the Galaxy S22 Ultra. Actual TCL and receiver acceptance remains pending until the hardware is available. Keep code completion, exact-source CI and physical acceptance separate in the final report.
