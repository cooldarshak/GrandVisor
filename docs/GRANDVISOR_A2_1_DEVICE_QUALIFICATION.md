# A2.1 device qualification — separate from coding and CI

**A2.2 update:** for routine automated screening, the one-click campaign and separate pilot ZIP workflow in [A2.2 implementation dispositions](evidence/plan-a2-2-2026-12-11/implementation-dispositions.md) supersede the individual manual benchmark steps below. The manual physical qualification matrix remains applicable.

Use the exact non-release candidate APK from the `native-rust` candidate Actions run; the isolated pilot is a second APK in that **same** run. Do not treat a green build, emulator callback, or texture-update count as physical moving-picture or audio proof. Keep authorized playback, normal device settings and the same available source rendition. Do not change DRM/security settings to qualify a route.

## 1. GrandVisor continuity and map regression

1. Install the signed GrandVisor candidate as the usual update. In Settings → Diagnostics enable **Enable diagnostic logs**. Temporarily enable **Developer rendering experiments** on a phone only when a named experiment requires it. Start with ordinary Standard playback, one audible recorded broadcast feed, 1× speed, fixed available manual quality, Track map and timing tower on. Note build, device, network, refresh rate, quality and replay anchor. Start at a reproducible scene with movement, not a replay break.
2. Let the main feed play for 15 seconds. Add three onboards (1→4), wait for all intended pictures, remove two, add them again; then 4→8→4→1 and 5→1. Try same-count replacement, quick successive edits, cancel, seek during preparation, pause/resume. Repeat identical operations at least three times cold/warm, noting when the main moving image, audio, newly selected moving image, pending badge and any black screen or frozen picture begin/end. The pending badge is truthful; a genuinely unready cold surface can still show preparing. Count freezes, not just text. Main continuity is not instant new-feed availability.
3. Repeat the 1→4 and 4→8 transition with Settings → Advanced → Rendering → **Prepare clear composed timeline before handoff (experimental)** OFF and ON in alternating order (diagnostic logs must remain enabled; on a phone enable Developer rendering experiments first). This applies only to eligible finite clear sessions. If unavailable or a fallback occurs, report it rather than modifying the route. The same-player source-only candidate must not allocate a second video decoder during preparation.
4. Unlock the map and drag around **all four** corners and edges using the move grip; try moving the actual track projection to the edge even when invisible map-panel padding passes outside the canvas. Resize, change label size/rotation, lock, save the layout, reopen, rotate the display, repeat with tower visible, free versus docked/reserved layouts, and TV D-pad. Check the track, driver labels, drag/lock and resize controls remain visible/reachable as appropriate; note any clipping, dead zone or unexpected snap-back.
5. Use an external observation/video only where allowed and comfortable; never change secure-output protections or use unsupported capture. Use an ordinary stopwatch if not recording. Note exact action order and elapsed gaps. These subjective observations supplement the internal monotonic receipts; only an appropriate physical witness qualifies display cadence.

## 2. Automatic targeted comparison

Return all manual Rust experiments and **Prepare clear composed timeline before handoff** to OFF before starting the automatic comparison (it manages its own flags). In the player open **Layout → Diagnostics → Confirm a single A3 pair**. Under A2.1 remaining A2 confirmation pairs, choose **Confirm A2 · A2 1 SOURCE TIMELINE · 4 feeds**. The two arms are automatically ordered and tested at the same replay anchor. Let it finish without altering playback, quality, map or network. Do not reuse an old arm.

Then individually confirm the failed or unqualified earlier pairs:
- A3 Selection authority, Metadata payload, Archive lane, Fused map pose, Retained map GLES and Retained tower GLES.
- Original A2 Descriptor only 4 and 8, Atlas 4, Instancing 4, Row offscreen 4, Selection shadow 1, Map pose 1, Scheduler shadow 8. Single-feed selection authority is explicitly not eligible; don't force it.

Use at least three complete balanced AB/BA comparisons for screening, on the same anchors; retain unavailable, fallback, interrupted, and failed arms. Match thermal/charging/brightness/refresh/network conditions. Export every JSON in **Download/Pitwall/Benchmark/PlanR/** plus the corresponding timestamped **Download/Pitwall/** logs, preferably as ZIPs. Include device/build identity and visual/audio observations. A screen with a miss-only metadata path or no events in the measured lane window is not evidence of a speedup or regression of that candidate.

## 3. Separate native player A/B APK

In the same candidate Actions run, use artifact **grandvisor-a21-player-pilot-NOT-PRODUCTION** (contains `app-debug.apk` and sealed `app-debug.json`). This is an independent synthetic-video-only diagnostic, application ID `app.grandvisor.playerpilot`; it is not a replacement/update for GrandVisor.

Install it alongside GrandVisor and open **GrandVisor A2.1 Player Pilot**. Keep it foreground without interaction until the report completes (12 four-second arms plus setup/retirement; allow a few minutes). For each available synthetic AVC and HEVC fixture it runs A=Media3, B=Rust NDK, B, A, A, B on the same advertised hardware codec and TextureView, with explicit one-at-a-time release; it checks actual codec identity and refuses mismatched/incomplete comparisons. No account, network or audio is used. Tap **Share benchmark report** and send the JSON together with the attached package identity JSON. For devices where share is unavailable, an already authorized ADB connection can export the app-owned report:

```sh
adb shell run-as app.grandvisor.playerpilot cat files/player-pilot.json > player-pilot.json
```

On both phone and TCL TV, record firmware/device, thermal and power state, whether the synthetic pattern moved smoothly, and failures/codec unavailability. Repeat at least three independent runs if evaluating performance. Native player replacement is **not** authorized by a synthetic win: real streaming, audio, captions, adaptive selection, official DRM, Cast, lifecycle and protected/platform-supported output parity are separate later gates. Texture callbacks are not a physical scanout verdict.

## 4. Remaining A2/A3 physical matrix and acceptance

After focused triage, run qualifying missing cells rather than repeating accepted identical evidence: phone Wi-Fi/mobile, supported TV network, 1–8 feed directed transitions, quality and 1×/1.5×, network disruption/recovery, map/tower OFF/MAP/TOWER/BOTH, resource/endurance 20–60 minutes, seek/cancel, caption/audio, local and supported Cast, PiP/lifecycle, live and protected route parity. Existing physical inventory retains 56 directed transitions and 48 resource cells (128 required cases total). Qualifying receipts require exact build, device, action, owner, source, PTS, geometry, picture identity and capture evidence. Unknown, unmatched or unsupported cases are not passes; independent promotion review remains separate.

No alternative renderer/player/provider shipping change should be inferred from this test APK. A2.1 coding may be finished while physical qualification remains pending.
