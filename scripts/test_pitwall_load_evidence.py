import tempfile
import unittest
from pathlib import Path
from pitwall_memory_gate import inspect_load_log


class LoadInventoryTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.path = Path(self.temp.name) / "capture.txt"

    def header(self, segment=1, pid=42):
        return f"=== PITWALL_CAPTURE id={pid}-100 segment={segment} utc=2026-11-29T00:00:00Z uptimeMs=1000 ==="

    def row(self, kind, body, generation=1, audio=1, pid=42, eligible=True):
        return (f"11-29 00:00:00.001 {pid} 70 I PitwallPlayback: ARCHIVE_LOAD_{kind} "
                f"policyId=1 generation={generation} eligible={str(eligible).lower()} "
                f"audioChild={audio} captionChild=-1 observedPending=1 {body}")

    def decision(self, stamp=2000, active=1000, playing="false", normal="true",
                 actual="true", low=-1, high=-1, **kwargs):
        return self.row("DECISION", f"elapsedMs={stamp} positionUs=0 bufferedUs=24000000 "
            f"speed=1.5 playWhenReady={playing} rebuffering=false lastRebufferMs=-1 "
            f"delegateContinue={normal} actualContinue={actual} activeBytes={active} "
            f"targetLowUs={low} targetHighUs={high} scope=SAMPLED_DECISION", **kwargs)

    def lane(self, event="START", task=1, child=0, retry=0, stamp=1000, transferred=0, **kwargs):
        return self.row("LANE", f"event={event} observedElapsedMs={stamp+1} eventElapsedMs={stamp} "
            f"task={task} child={child} retry={retry} mediaStartMs=0 mediaEndMs=5760 "
            f"durationMs=500 bytesLoaded={transferred}", **kwargs)

    def inspect(self, *rows):
        self.path.write_text("\n".join(rows) + "\n")
        return inspect_load_log([self.path], 42)

    def test_matched_and_unselected(self):
        report = self.inspect(self.header(), self.lane(), self.lane("COMPLETE", stamp=1500,
            transferred=12345, retry=-1), self.lane(task=2, child=5),
            self.decision(active=100_000_000))
        self.assertEqual(report["physical_release"], "NOT_ELIGIBLE")
        g = report["generations"][0]
        self.assertEqual(g["lanes"]["VIDEO"]["matched_transferred_bytes"], 12345)
        self.assertEqual(g["unselected_callbacks"], 1)
        self.assertEqual(g["sampled_peak_paused_default_bytes"], 100_000_000)
        self.assertEqual(report["sample_queue_residency"], "NOT_MEASURED")

    def test_generation_switch_does_not_join_tasks(self):
        r = self.inspect(self.header(), self.lane(child=1), self.decision(),
            self.lane("COMPLETE", child=1, generation=2, audio=2, stamp=2500, transferred=123),
            self.decision(generation=2, audio=2, stamp=2600, active=150000000))
        self.assertEqual(r["generations"][0]["unclosed_selected_starts"], 1)
        self.assertEqual(r["generations"][1]["unselected_callbacks"], 1)
        self.assertEqual(r["observed_selection_transitions"][0]["after_audio"], 2)

    def test_retry_and_missing_start_not_counted(self):
        r = self.inspect(self.header(), self.lane(retry=1),
            self.lane("COMPLETE", stamp=1500, transferred=123, retry=-1),
            self.lane("COMPLETE", task=2, stamp=1500, transferred=123, retry=-1))
        lane = r["generations"][0]["lanes"]["VIDEO"]
        self.assertEqual(lane["matched_completions"], 0)
        self.assertEqual(lane["unmatched_terminals"], 2)
        self.assertEqual(lane["retry_starts"], 1)

    def test_context_and_null_peaks(self):
        r = self.inspect(self.header(), "=== CONTEXT FROM PRIOR SEGMENTS ===",
            self.decision(active=99999999), "=== END CONTEXT ===", self.lane())
        self.assertIsNone(r["generations"][0]["sampled_peak_active_bytes"])
        self.assertEqual(r["generations"][0]["decisions"], 0)

    def test_invalid_decisions(self):
        for row in [self.decision(normal="false", actual="true"),
                    self.decision(normal="true", actual="false"),
                    self.decision(low=-1, high=2000),
                    self.decision() + " activeBytes=999",
                    self.decision(pid=43)]:
            with self.subTest(row=row), self.assertRaises(ValueError):
                self.inspect(self.header(), row)

    def test_same_generation_selection_conflict(self):
        with self.assertRaises(ValueError):
            self.inspect(self.header(), self.decision(), self.decision(audio=2))

    def test_missing_capture_and_mixed_pid(self):
        with self.assertRaises(ValueError):
            self.inspect(self.decision())
        with self.assertRaises(ValueError):
            self.inspect(self.header(pid=43), self.decision())

    def test_measured_hold_not_default(self):
        r = self.inspect(self.header(), self.decision(normal="true", actual="false",
            low=25000000, high=30000000))
        g = r["generations"][0]
        self.assertIsNone(g["sampled_peak_default_bytes"])
        self.assertEqual(g["decision_counts"]["MEASURED:PAUSE:HOLD"], 1)


if __name__ == "__main__":
    unittest.main()
