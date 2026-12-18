# Continuation critical review — 10 December 2026

Sol reviewed the metadata earliest-expiry optimization: no blocking source finding; a stale lower bound causes an extra scan, and expiry removal and candidate reconciliation remain under the cache monitor. Sol requested mixed playlist/init deadlines in both orders with warm/raw and native candidate reconciliation; these tests were added and passed.

Sol reviewed the Plan V native-rust manual build path: exact current application and native proof stages remain required, with historical baseline and feature-branch retry checks preserved. Sol requested explicit binding of the script baseline to the dispatch event and rejection of native-rust retry-origin native artefacts. Those safeguards and negative tests were added. Fourteen Plan V Python tests pass. No workflow was dispatched, and this review is not Android or physical qualification.

The repaired map host JNI probe (1032e3a4) passed 1,200 frames and 19,074 commands with zero maximum coordinate error, and rejected duplicate and invalid inputs. This does not establish Android display fidelity. Cast scene, layout and overtake JavaScript tests, receiver syntax and packaged module graph passed as host checks; they do not establish physical Cast behavior.

The first focused Android JVM run compiled the current app and unit-test sources, then reported four metadata candidate test failures. Analysis found that when the first cache operation was insertion into an empty candidate cache, no index observer was attached before insertion. A prior empty lookup or later emptying prune could attach; not every prior session was inactive. The fix attaches during initial empty pruning and a rerun is pending.

Four-ABI cargo-ndk link passed for native tree `4768c784bd6acf8cbecf40d823aa295911191fa0` after fixing the Android-only HUD trim JNI closure. ELF machines and build IDs were verified, including 16 KiB LOAD alignment for arm64 and x86_64. AArch64 exports include retained map, HUD GL, tower order, session, lane and metadata JNI entry points. Build IDs: arm64 `0686d0c328495c3728f4bff5aa43efe7d7370a01`, armv7 `fbbddc032f570e85a0978d9c953f7042e1b69e80`, x86 `7590e26b22a62780be0b920f10ecafc300e990f9`, x86_64 `bcde57b88794b3b5a2eacba18ae1c4019ecb6746`. This is native linking, not an APK or device test.

A bounded, module-by-module Python run passed 632 tests after updating the tower sampler wiring assertion for the native order candidate. One module, `test_instrumentation_gate_collection`, timed out at 35 seconds and was not counted as passed; it is being retried separately.

Sol reviewed the cold candidate attachment fix: no blocking source issue. Empty-cache `op3` now precedes the first `op1`; late nonempty enable remains fail-closed, OFF closes the observer, and an invalid handle falls back. The focused fixtures cover cold init and playlist insertions, mixed deadlines and a surviving candidate hit after pruning. Failed OPEN/op3 regression coverage remains desirable. The focused rerun passed 18/18 cache and candidate tests.
The previously timed-out module passed all 19 tests on a separate 51.902-second rerun. Total module-wise Python result: 651/651 across 90 script modules; this is host verification only.

After source freeze, focused JVM verification passed 19/19: metadata cache 13, candidate 5 and lazy snapshot 1. Cold-insert activation/expiry is committed as d473d916, and scoped lazy map projection as d964feb2. The helper test verifies demand and order; actual no-projection route counters remain open.
