# Plan A1 fixture inventory — 2026-12-09

This inventories local files observed in the coding workspace. It is not a test result, a signed release receipt, a marked-picture witness, or proof that any environment variable was configured during a test. Fixtures and controls must be rehashed in the actual execution environment.

| Item | Observed identity | Scope |
| --- | --- | --- |
| `/workspace/the predecessor project-fixtures/tiles/source_tiled_2x2.hevc` | SHA-256 `ab30204be50804d8deafb9549f66e931faeb32d8901cb51a6d68349a86618bc8` | Local synthetic HEVC tile input; selected tests look under `the predecessor project_HEVC_TILE_FIXTURE_DIR`. |
| `/workspace/the predecessor project-fixtures/tiles/tile_fixture_2x2_manifest.json` | SHA-256 `e0b905853373f905e4f46979f0e1369c3de6bebd776edb2e2089ca1895e281ce` | Local fixture manifest; not a physical display oracle. |
| `/workspace/the predecessor project-fixtures/g0` | 414 files; SHA-256 `17431563df8bb5acbed0382952ec6e22c5d273270252f7acaf879ae431e9e4ca` of sorted relative-path `sha256sum` lines | Inventory of this local tree, not a declaration that each file was used. Reproduce with `(cd /workspace/the predecessor project-fixtures/g0 && rg --files -0 | sort -z | xargs -0 sha256sum | sha256sum)`. |
| `/workspace/the predecessor project-phone-test/apk/app-debug.apk` | SHA-256 `b34ff52b087e1f4a2b827760f67558f1868787b93ba6185322dce8324e44847b`; package version `1.0.2266`, code `102266` | Not the requested Build 1162 control; do not use it as that baseline. |

Build 1162's exact APK hash, signing certificate, ABI set, and harness provenance remain **UNKNOWN** until independently obtained and verified. A synthetic marked-camera/slow-source fixture and its negative controls also remain **OPEN**. Fixture-gated tests that skip when an environment variable is absent are not passes; record executed and skipped cases independently.

## Verified Build 1162 baseline (subsequent local retrieval)
Read-only GitHub Actions query and download on 2026-12-09. Run 48276977193 (prior repository actions/runs/48276977193), source `a31b87f46ec1dbd5a120ef13eb7f58f6fce65db0`, successful candidate workflow. Artifact `16271335179`, name `pitwall-plan-u-v-phone-candidate-NOT-RELEASE`, GitHub archive digest `43db61b63f109d53279d0adb60c2a27101c7d19fdbbed3ea32c1a49733ad98fb`. Downloaded APK SHA-256 `c313cfa68ed98d412f3d4badcabae00c299f69070343bcaf7c72322dfa22da4c` matches the candidate manifest and identity file. AAPT identifies version 1.0.2324 (versionCode 102324), matching the metro log. Manifest reports 315 focused JVM tests, native host regression passed, 16 marked emulator tests as recorded (prior count ambiguity remains), full release matrix NOT_RUN and physical acceptance PENDING. This is an exact source/APK control, not release signoff. The 130 MB APK is not committed.

Historical source/run references (no cross-build performance pooling):
- Build 1127: run 47878275418, source e36c990a5c98c914bafc255aaf127d0169dde7fc, successful.
- Build 1142: run 48065429866, source 428d1b1c9dec0e409ab141a5258205357347372b, successful.
- Build 1153: run 48126437049, source a60d9127851aef0aef8e8c8ff1dae2410f15f661, successful.

The direct motion and five-crop synthetic assets/generators now in androidTest are additional marked regression fixtures, not actual authorized streaming or independent physical display evidence. Their instrumentation is pending runtime qualification.
