# GrandVisor TV identity migration

Date: 2026-12-10. Branch: `feature/architecture-g-rust-stitching`.
Source before this rename: `0e86ca833c640635a5d21557970771318c939853`.
Owner requested a full rebrand from the previous names to GrandVisor; the already-approved separate-install application-ID policy remains applicable. Plan A2 is still planning only.

## Active identity

| Item | New value |
|---|---|
| App display name / TV banner | GrandVisor TV |
| Android namespace, Kotlin and Java packages | `app.grandvisor` |
| Android application ID | `app.grandvisor` |
| Instrumentation application ID | `app.grandvisor.test` |
| Macrobenchmark namespace / target | `app.grandvisor.macrobenchmark` / `app.grandvisor` |
| Source package paths | `app/grandvisor` across main, debug, Android tests, JVM tests and macrobenchmark |
| Native JNI exports and symbol verifiers | `Java_app_grandvisor_*` |
| Current brand-specific diagnostic tags | GrandVisor-prefixed |
| Current build artifacts | `grandvisor-*` |
| Official release APK | `grandvisor-tv-<version>.apk` |
| Fixture environment variables | `GRANDVISOR_*` |
| Synthetic local manifest host | `grandvisor.invalid` |

Both historical Android IDs are separate packages. The GrandVisor APK will install separately; sign in again, re-pair receivers and import layouts using the existing supported export/import mechanism. No automatic transfer of private data. The current build must compile the new JNI namespace and cannot reuse prior app or JNI/Swappy binaries. New build tools verify signed current-identity upgrade or explicit historical-package isolation; an old-package comparison must never be reported as an upgrade.

The existing internal Pitwall wire protocol, crate/library names, diagnostics directory and format contracts are not among the requested old brand names and remain stable. No change to authorization, DRM, network, quality, playback or rendering algorithms was made.

## Explicit historical and external identity exceptions

- The GitHub repository is still `cooldarshak/the predecessor project`. Preserve the actual remote address, updater endpoint, pinned evidence URLs and exact repository identity checks; the repository itself was not renamed.
- Retain the real package IDs `app.the predecessor project_custom` and `app.pitlane_custom` only in historical APK classification/isolation checks, negative namespace tests, and immutable evidence. The historical Build 843/972 artifact names remain exact.
- Original copyright and historical audit/benchmark records keep their original names, source paths, tags, hashes, and identity. A2 annexes use source names at their pinned review revision. The previous migration report is available at its original pinned commit (prior repository blob/058a1b3a/docs/PITLANE_RENAME_2026-12-09.md).
- The unrelated substring in `SubsampleMapExposes` is not a brand name and is not rewritten.

This is a current-source rename, not a rewrite of Git history, historical evidence, other repositories, or external provider configuration. No build dispatched.

## Verification

- Full tracked-tree scan before the final report update: 1,343 files, 1,323 UTF-8 text files and 245,646 lines, 20 binaries. Automated search classified every old-name match (including the broader substring scan); no tracked path contains the old names and no active branding remains. Historical/external identifiers and the unrelated camel-case test name are explicit exceptions. This is an exhaustive rename scan, not a claim of a fresh semantic manual audit of every source statement.
- Three independent specialist passes reviewed app/manifest/updater/receiver integration, native/JNI/test/browser/fixture code, and workflow/packaging identity contracts.
- All 91 Java/Kotlin JNI declarations match the source exports: 88 Rust and 3 C++. This establishes static naming parity, not linked ABI runtime proof. 381 test/debug/macrobenchmark Java/Kotlin package-to-path checks passed.
- Full Python host regression suite: 601/601 passed in 57.343 seconds. Historical separate-install checks exercise both predecessor IDs, marker and UID isolation failures and unexpected package rejection; incompatible namespace reuse is refused.
- All three browser test scripts and receiver packaging smoke passed. The M75 historical planner probe now reads its real original source path and verifies its exact Git blob before relocating the package in the generated comparison source. Prior rename had incorrectly changed the pinned path.
- TV banner regenerated from the reproducible icon generator with width-fitted GrandVisor TV text; visually checked. All other binary assets retained. Staged whitespace checks passed.
- Android assembly, fresh four-ABI link, physical device installation, playback and performance remain unverified. No APK build or workflow dispatched; Plan A2 implementation remains not started.

## Independent Sol-only re-audit and first build preparation

Re-read the tracked tree at `4e533beea2c5af6a4ac12da907039b651803b5ad` without specialist agents: 1,343 paths, 1,323 UTF-8 files, 245,656 lines, 20 binary files. Broad case-insensitive substring scan and explicit classification found no old active product identity or tracked filename; all 29 non-archival matching lines were real repository/URL references, old APK/fixture identities, their negative tests, this migration documentation, or an unrelated camel-case word. Historical evidence remains unchanged. Independently matched all 841 package declarations to actual source directories and all 91 JNI declarations to the 88 Rust plus three C++ exports. XML and shell syntax passed; the three browser scripts, receiver packaging smoke and nine historical M75 fixture contract tests passed.

The mandatory full-build installation control originally downloaded the signed APK from Build 843 (run 45441485463), but the API now lists only its host and video fixture artifacts. The APK artifact is unavailable, so dispatching unchanged would fail. Replaced that selector with the verified immediate predecessor, Build 1166 (run 48338620607, artifact 16301943888, source `12f1647cf0584c3697e6ca98040c2fc26d431e16`). Downloaded its APK and independently matched SHA-256 `d509d091e7aaf6185a8f7f55d92a0f177efa7099bd9abf124646ae6ef2d8f22b` to its successful candidate receipt. It has four ABI libraries including Swappy; the workflow pins that exact digest and still requires the signer, native packaging, fresh link and installation isolation checks. It is a prior diagnostic candidate, not an accepted physical release. No prior app/JNI binary is reused in the new app. Use a fresh full current-source build, not a candidate-only reuse lane. The optional Build 972 footprint artifact still exists as of this audit.

Independent full host regression re-run after the CI predecessor correction: 601/601 tests passed in 59.520 seconds. Android compilation and linked-device verification remain the responsibility of the fresh build.

## Build 1167 repair and final application ID

The owner subsequently requested removal of the application-ID suffix. The active installation ID is now exactly `app.grandvisor`; the test target and all current artifact names also use the suffix-free identity. The namespace and JNI exports remain unchanged. Build 1167 stopped before APK assembly; all observed failures and an additional stale M66 probe assertion have been corrected and locally checked as detailed in the [consolidated engineering ledger](PITWALL_PERFORMANCE_AUDIT_PLAN.md). No app from the intermediate identity was published. New build uses fresh source and intact signing, four-ABI, installation and regression gates.
