"""Regression contracts for the Build 1001 runtime repairs."""
from pathlib import Path
import unittest

ROOT=Path(__file__).resolve().parents[1]
MAIN=ROOT/"app/src/main/java/app/grandvisor"
TEST=ROOT/"app/src/androidTest/java/app/grandvisor"

class Build1001RuntimeContract(unittest.TestCase):
    def test_cast_revokes_job_slot_before_inline_cancellation(self):
        s=(MAIN/"AppState.kt").read_text()
        i=s.index("val disconnectedJob=localConnectionJob")
        self.assertLess(s.index("localConnectionJob=null",i),s.index("disconnectedJob?.cancel()",i))
    def test_raw_parent_metrics_not_mislabelled_as_independent_surface(self):
        s=(TEST/"OverlayProductionComparisonAndroidTest.kt").read_text()
        self.assertIn("candidate.panelStrategy==0 && !candidate.fullRaw",s)
        self.assertIn("atlasStats.frames >= if(candidate.fullRaw) 10L else 1L",s)
        self.assertIn("Complete raw panel not actually presented",s)
    def test_minified_runner_keeps_same_assertions_and_marker(self):
        runner=(TEST/"tiled/MinifiedNativeProofRunner.kt").read_text()
        check=(TEST/"tiled/MinifiedNativeRuntimeAndroidTest.kt").read_text()
        script=(ROOT/"scripts/run_rendernode_instrumentation.sh").read_text()
        self.assertIn("verifyMinifiedNativeRuntime(this)",runner)
        self.assertIn("super.onCreate(arguments)",runner)
        self.assertIn("replayIndexMark(index,0L,0L)",check)
        self.assertIn("replayIndexOffset(index,200L)",check)
        self.assertIn("MINIFIED_NATIVE_RUNTIME_OK",check)
        self.assertIn("runner=app.grandvisor.tiled.MinifiedNativeProofRunner",script)
        self.assertIn("MINIFIED_NATIVE_RUNTIME_OK",script)
    def test_emulator_capability_scope_is_explicit(self):
        s=(TEST/"tiled/ClearEmulatorCodecProof.kt").read_text()
        self.assertIn("return explicitlyAllowed && emulator",s)
        self.assertIn("enabled() && !codec.isHardwareAccelerated",s)
        self.assertIn("if (!enabled()) return null",s)
        self.assertIn("info.isSoftwareOnly && !info.isHardwareAccelerated",s)
        self.assertIn("return guest?.name",s)
        for f in ("HevcSingleDecoderInstrumentationTest.kt","HevcComposedPlaybackInstrumentationTest.kt"):
            s=(TEST/"tiled"/f).read_text()
            self.assertIn("hardwareProof=",s)
            self.assertIn("NOT_TESTED",s)
    def test_research_stress_unchanged_and_publication_explicitly_shorter(self):
        s=(TEST/"R4RouteOwnershipSoakAndroidTest.kt").read_text()
        self.assertIn('getString("routeSoakSeconds")?:"600"',s)
        self.assertIn('"600"->600_000L',s)
        self.assertIn('"120"->120_000L',s)
        self.assertIn('else->error("Unrecognized route ownership duration")',s)
        self.assertIn("cycleCounter.get()<2",s)
