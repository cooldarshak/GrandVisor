# Signing and upgrade verification

The build identity is `app.grandvisor`. Workflow run number 1 of **GrandVisor signed
candidate** targets `1.0.2474` and Android version code `102474`. The new
GitHub Actions counter continues the version sequence after the last
distributed build. It must exceed the version installed on the test device.

In the new repository, configure the existing signing keystore and its
credentials as `APK_SIGNING_KEYSTORE_BASE64`, `APK_SIGNING_STORE_PASSWORD`,
`APK_SIGNING_KEY_ALIAS` and `APK_SIGNING_KEY_PASSWORD` Actions secrets.
Use the original key backup. GitHub does not export existing repository
secret values. Verify the previous APK with `apksigner verify --print-certs`
and read its Android version code with `aapt dump badging`. Compare its
public signer fingerprint and Android version code against the workflow's
defaults. The signing certificate from the previous signed candidates and the
version floor from build #1236 are the defaults. If the intended upgrade
baseline differs, set `GRANDVISOR_BASELINE_SIGNER_SHA256` and
`GRANDVISOR_BASELINE_VERSION_CODE` to the values verified from that APK. If a registered
Google Cast receiver is in use, copy its `PITWALL_CAST_RECEIVER_ID` variable
and validate the receiver before changing its deployment URL.

Run the candidate workflow on `rustnativev2`. It compiles the Rust libraries from
the current commit, runs focused Android tests, and publishes a candidate
artifact only after the application ID, signer, version and ABI checks pass.
It has read-only repository permissions and does not publish an update.

Install the accepted prior APK on a test device and verify saved app
state. Upgrade with `adb install -r <candidate.apk>` or the Android package
installer. Check saved layouts, settings, account state, playback and Cast.
Repeat on a clean install and on Android TV. Complete the existing hardware
and release acceptance checks before publishing a production release.

The updater in the new APK checks this repository. An APK already installed
before migration still checks its original update repository. The first
upgrade can be installed from the signed download manually. After release
approval, the release must carry `grandvisor-tv-1.0.<version>.apk` and
`SHA256SUMS` with a matching `v1.0.<version>` tag. Verify an older eligible
build can fetch release metadata and the checksum from this repository
before relying on automatic updates. New test baselines should use artifacts
generated in this repository.
