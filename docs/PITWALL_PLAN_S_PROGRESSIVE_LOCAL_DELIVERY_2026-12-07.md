# Plan S screenshot-only progressive delivery checkpoint

This batch changes the local clear finite replay data source for the explicit progressive-native profile. It does not change authorization, protected playback, casting, ordinary playback, or the 11-priority scope.

- Native independent first-picture delivery uses the exact previously validated output initialization and validates the entire declared aligned group timeline before releasing a complete IDR. It remains bounded to 1 MiB.
- Local Media3 can read this unit while the HTTP parent is arriving. A stable, native-generated two-unit representation for every local request uses a deterministic sequence pair. The completed parent remains independently verified; the continuation uses native-generated headers and its immutable original payload, skipping exactly the first picture.
- A complete-parent disagreement or post-prefix failure is terminal for that generation. Normal range retries use the same deterministic representation. Seek and retirement fence stale reads. There is no JVM HEVC stitching.
- This is a warm, clear, finite local playback path. Cold preflight/handoff still requires a complete group, and protected/rolling/casting routes retain their existing safeguards. It is not a claim that the entire progressive startup architecture is finished, or that actual presentation has been qualified.
- Kotlin and source wiring tests added. Full native/Android compilation and regression execution must use the exact new commit. No physical performance claim.
