# A2-33 isolated matched dashboard packages

Not part of the production Gradle project. Both synthetic workloads expose 1/4/8
placeholder tiles, 20 timing rows, pause/play, search field, scrolling, 100/200%
text buttons. Neither imports playback, account, or production data. No internet
permission. The platform widget styling and text scaling semantics differ; do
not interpret this as pixel-identical or equivalent accessibility.

Build the locked Slint crate using the adjacent README first. Set
`A2_SLINT_ABI_DIR` to the directory containing arm64-v8a and x86_64
`libgrandvisor_a2_slint_dashboard.so` and use Gradle 9.3.1 with JDK 17+,
SDK 37, AGP 9.1.1. From this directory:

    gradle :compose:assembleDebug :slint:assembleDebug

Install separately as app.grandvisor.a2.compose and app.grandvisor.a2.slint.
For the controlled experiment use the same device, display mode, system font
scale, thermal start, and interaction script: startup, 1/4/8 selection,
scroll, search and keyboard, text 200%, pause/restart, rotation, D-pad,
TalkBack. Record startup, PSS and CPU separately; use balanced repeated pairs,
not a single debug APK size or host timing. NativeActivity packaging alone
does not prove either focus or TV compatibility. Real hardware video-surface
integration is a separate acceptance step. Do not redistribute without
checking licensing. No production renderer promotion or playback claim.

Both test packages use the same synthetic launcher icon/banner and declare a
leanback launcher without mandatory touchscreen. They remain distinct from
the production application. Actual TV launcher appearance, D-pad, TalkBack,
IME and display/rotation parity are not inferred from the manifest.

After installing both exact isolated APKs on an explicitly chosen test device,
the bounded startup/PSS screen can be run using:

    python scripts/plan_a2_isolated_ui_qualification.py --serial DEVICE_SERIAL --receipt docs/evidence/plan-a2-2026-12-09/isolated-dashboard-packages.json

The script takes only already installed, hash-matched synthetic apps, starts
and stops only those test packages, checks actual PID/foreground, records three
balanced pairs, and retains unavailable scope. It does not install a package,
launch GrandVisor production, play video, or qualify gestures, accessibility,
CPU or hardware video. Run from the repository root.
