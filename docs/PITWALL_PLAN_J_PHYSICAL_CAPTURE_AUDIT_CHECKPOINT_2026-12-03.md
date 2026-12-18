# Plan J mobile capture audit checkpoint

This is an incremental evidence reader, not the complete physical harness.
Use the existing phone-compatible capture/export scripts. Start diagnostics
before opening the viewer; allow activation and warm-up before a separate
controlled capture. Keep every rotated log file. A full capture containing
startup/fallback/scene changes is intentionally inconclusive. Do not edit or
trim raw logs to manufacture a qualified seal.

Run `python scripts/plan_j_physical.py LOG1 LOG2 ...` on the exported files
in the analysis environment, not on the owner's phone. The checker correlates
capture IDs, sealed gauge samples, periodic scene snapshots, elapsed time,
renderer status and workload stability. It reports SHA-256 of input logs.
It is intentionally only a gauge/scene screen. Independent recomputation
from raw gauge values, verified actual video quality and all owner, video,
memory, thermal/display/identity and repeat-block gates remain required.
The existing Plan I physical verifier remains required for shell evidence.
No cross-APK performance pooling or default promotion.

Remaining audit: exact renderer lifecycle across surface destruction,
panel generations, transition and error injection; HWUI general layout
admission; source/quality proof; capture start/stop integration and repeat
matrix; CI dependency preflight and historical artifact validation.
No build dispatched. Python and Android tests added but not yet executed.
