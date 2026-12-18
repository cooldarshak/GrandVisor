# Pitwall F1 TV: Build 1015 handover for read-only CI status check
Date: 2026-12-02 (IST)

## 1. Exact instruction for the new chat

The user requests **only a live status check of the latest Android debug APK GitHub Actions build on the active branch, and whether it is green or not.** Treat this as a read-only task. Do not resume implementation, performance research, diagnosis, optimization or any previous handover plan. Do not fix anything, analyze benchmark results, change files or settings, commit, dispatch, rerun or cancel a workflow, publish an APK, or start monitoring/automation. Do not ask for authorization to do any of those things. Stop after reporting the verified status.

## 2. Repository and known run

- Repository: `cooldarshak/the predecessor project`
- Active branch: `feature/architecture-g-rust-stitching`
- Workflow: `.github/workflows/android-debug-apk.yml` (Android debug APK)
- Latest known build at the previous chat's verification: **1015**
- Run ID: `46889432032`
- URL: prior repository actions/runs/46889432032
- Tested source commit: `a60078073ee42600a95c57f1025ed21a8e3f3fca`
- Dispatch: 2026-12-02 13:14:48 UTC (18:44:48 IST)
- Last verified status in previous chat: in progress, not yet green.
- The documentation-only handover commit is separate from the source commit being tested. This branch uses explicit workflow dispatch, and the workflow excludes Markdown/docs pushes. Do not mistake a newer documentation HEAD for an untested replacement build or trigger a build because the SHAs differ.

## 3. How to verify live status

Use the connected GitHub tools, or Composio's authorized GitHub tools if needed. Read the latest workflow runs for the named branch and workflow. Identify the newest applicable Android debug APK run (exclude unrelated workflows; if a newer applicable run exists, report that run instead of blindly assuming 1015 is latest). Fetch its current workflow-run status and conclusion, including the latest attempt if applicable. Use the known run ID above to retrieve Build 1015 directly when it remains latest. If necessary, inspect job statuses with pagination to avoid interpreting the first page as the complete run. Do not modify the repository or Actions state. Live GitHub data, not this handover's historical status, is the source of truth.

A green build means the workflow is completed and its conclusion is success. A queued/in-progress/waiting run is not yet green. A completed failure, cancelled, timed-out, action-required, neutral or other non-success conclusion is not green; report its exact state. If GitHub access fails, say the current status could not be verified. Never infer success from a prior chat, a successful compilation, or individual passing jobs. Do not equate a green workflow with proven performance gains or physical-device acceptance.

## 4. Context for identification only (do not act on this)

Build 1014 (run 46875234628) failed: 47 passed jobs, 6 failed jobs, 9 skipped; 558/562 Rust screening cases passed. The TV route soak had an EGL native crash, three Rust trials fell back to JVM, and one sampled a retained native engine. Downstream research stages were blocked.

Build 1015 contains the consolidated recovery commit above: 13 files modified, TV SurfaceHolder lifecycle fencing, bounded native deadline recovery and diagnostics, strict native-owner retirement checks, improved frame-gap metric extraction and evidence eligibility, exact matched-block verification, and a mandatory decision artifact check. All 289 host regression tests passed, YAML and diff checks passed, and the remote tree matched the verified tree. Android runtime verification was pending when the build was dispatched. The earlier rejection logs did not prove the precise native error; the deadline explanation was a hypothesis. This context is not a request to investigate.

Build 1015 dispatch inputs:
```json
{
  "android_emulator_proof_only": true,
  "rust_feed_matrix_proof": true,
  "rust_research_tier": "focused",
  "rust_adaptive_proof": true,
  "hud_deep_proof": true,
  "android_test_layout": "parallel"
}
```

The intended proof includes 562 initial Rust screening cases, up to 432 adaptive cases, up to 60 additional quality/feed-count probes, up to 50 ten-minute endurance cases, 390 G.0 benchmark trials, deep HUD testing, and both phone and TV route ownership soaks. No distributable APK is expected from this proof-only run. Actual decision analysis and physical-device acceptance are explicitly outside the current task.

## 5. Required reply format

Return a short answer only:

- **Build [number]: GREEN / FAILED / IN PROGRESS / QUEUED / CANCELLED / other exact verified status.**
- Direct GitHub Actions link.
- If access is unavailable, clearly say status could not be verified.

No failure investigation, job-by-job report, performance analysis, additional suggestions or next-step plan. Do not change anything, even if the build fails. Await a separate explicit user request for any further action.

## Copy-paste prompt for the new chat

Read this handover in full from repository `cooldarshak/the predecessor project`, branch `feature/architecture-g-rust-stitching`, file `docs/handovers/PITWALL_BUILD_1015_LATEST_CI_STATUS_ONLY_2026-12-02.md`. Check the live status of the latest Android debug APK GitHub Actions build on that branch (last known Build 1015, run 46889432032). Tell me only whether it is green or not, its actual current status, and the run link. Do not investigate failures, analyze results, make changes, trigger/rerun/cancel builds, or take any other action. This is a read-only status check, nothing else.
