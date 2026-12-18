# Plan S / SF — physical phone test checklist (Galaxy S22 Ultra)

Use Build #1133, the predecessor project 1.0.2266 (prior repository actions/runs/48014234848/artifacts/16149655199), the exact tested, CI-signed debug APK from the new branch workflow, not the local development debug APK and not an older build. Confirm version/source on the app's About/diagnostics display against the build provenance. Install as an update if Android accepts the existing app signature; do not uninstall or clear data merely to make a mismatched local APK install. These are physical diagnostic trials, not an official release or a claim that the performance targets passed.

## First priority — reproduce the original transition / early delivery failures

1. Choose an authorized *recorded replay* with at least eight available feeds (nine or more if possible for the eight-feed equal-count replacement). Start one audible feed. Set playback to 1×, single decoder and Rust. Choose ordinary Grid, Main + strip or TV layout rather than a saved/custom layout, and wait for timing data to load. Leave your actual quality preference, commentary, and caption selection fixed. If captions are offered, select a visible language for the continuity trial.
2. In Settings → Diagnostics, enable diagnostic logs. Open Layout → Diagnostics, or use the Settings diagnostics menu; choose **Run automatic progressive Rust playback test**. Do not change feeds, quality, network, layout or refresh setting during the run. It executes 1/4/8 windows and available directed count transitions, same-count replacements/restores, quality changes, seeks and an app-only controlled media interruption.
3. Watch for the original issues: undersized single feed after removal, wrong or repeated tiles/crops, old/new frame mix, long frozen video/spinner, unexpected audio programme, lost/incorrect captions, and map/tower motion or P1 order regressions. Note the action name/feed count and approximate time if an issue occurs. Stop using the diagnostic Stop control if it is unusable or the phone becomes uncomfortable; an incomplete report is useful.
4. Export the report from `Download/Pitwall/Benchmark/PlanR/` and the associated Pitwall diagnostic logs. The internal verdict checks exact geometry, selected programme/CC, generation and delivery evidence; a COMPLETE run alone is not a passing result. If eligible early delivery declines, the logs give the exact native/source stage and epoch. Do not send account credentials, session tokens, protected content recordings or raw entitlement/DRM data.

## Second priority — short matched physical performance windows

For each run use the same replay, timestamp (within one second), audible feed, per-feed quality, captions, commentary, layout, overlay settings and network. Match brightness, power mode and starting temperature; allow the device to cool naturally. Do not change quality or disable thermal protections to manufacture a favorable result.

In Settings → Diagnostics select **Run matched 1/4/8 device windows** with one audible feed. This is three 60-second windows, plus a short single-feed retirement observation. It does not repeat the large directed sweep or inject a fault. The report records the actual attached video output path, measured display rate, source dimensions, application-frame metrics, CPU/PSS/graphics/native/Java, GC, sampled battery/thermal and post-return ownership.

- Refresh A/B (SF-25/S-31): use the phone's normal Motion smoothness settings to run Standard (60 Hz) and Adaptive (up to 120 Hz) separately. Do not assume Adaptive actually delivered a stable 120 Hz. The comparison requires the application's attached display samples to establish both rates.
- Renderer A/B (SF-18): only for supported **clear replay**, enable the phone's developer rendering experiments and use the **Clear-video SurfaceView** control. Compare OFF vs ON at the same refresh setting. Actual attached output, not the toggle, qualifies the comparison; any automatic fallback is unqualified. Do not use this experiment with protected/casting/replay-clip capture.
- Thermal / memory (SF-20/26/S-35): compare the same windows after normal cool starts. Diagnostics do not attribute all device power or graphics residency to the app. Stop at critical thermal state or discomfort; no artificial overheating.

Host comparison, after the two reports are available:

```
python3 scripts/plan_sf_acceptance.py candidate.json --baseline baseline.json --device-axis refresh
python3 scripts/plan_sf_acceptance.py candidate.json --baseline baseline.json --device-axis renderer
```

A sampled match is still not physical scanout or a performance release verdict.

## Third priority — direct source preload and network recovery

- S-12: with one direct **clear recorded replay** feed, compare the manual Standard profile with **Direct source preload**. In the picker, unpick the current feed and explicitly choose exactly one alternate offered channel; commit promptly (2.5-second bound). This is source preparation only, not a decoder or second playback. A source-prepared/consumed log means the same candidate source was used; a decline or expiry is expected for unsupported/protected/low-headroom paths. Note whether the visible transition feels quicker, and retain the logs for `S12_DIRECT_PRELOAD_*` stage timing. Repeat comparable selections rather than claiming improvement from one sample.
- S-24: optional, on an ordinary real playback route, use the existing **Observe current live / replay / Cast session** diagnostic. If convenient and you consent to mobile data use, change Wi-Fi to mobile data or back using Android's normal controls within the 60-second observation. The report records sampled actual default-network continuity/recovery and distinguishes user action/owner/seek changes. This is separate from the controlled app-only media interruption. No radio changes are performed by the app.

## Fourth priority — actual feature parity

After the first results, manually exercise named presets/free arrangement/Snap, resize/lock/opacity and intentional map/tower overlap; portrait and landscape; captions/commentary and selected manual quality; live and protected authorized replay; Google Cast and Pitwall Cast if available. Check the same feed/video identities and one-decoder local ownership where applicable. Protected surfaces must remain protected; do not try to capture them. TV DPAD/low-RAM TCL and receiver-specific acceptance are separate and should not be inferred from phone tests.

The first priority report is sufficient to begin evidence-led follow-up: there is no need to run every physical scenario before sharing the first result.
