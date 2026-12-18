import unittest

from plan_a26_report import pair_result, percentile, score


class A26ReportTest(unittest.TestCase):
    def test_missing_times_and_stale_frames_are_never_instant(self):
        self.assertEqual(percentile([], 100)["result"], "NO_SAMPLES")
        self.assertEqual(percentile([1, None, 3], 100)["result"], "INCOMPLETE")
        self.assertEqual(percentile(list(range(1, 21)), 18)["p95Ms"], 19)
        trace = dict(id=1, firstMovingRequestedAtlasEglMs=42, hasMovingRequestedEglEdge=True,
                     nextUiFrameCallbackMs=20, warmedMetadataConsumption={"fragments": 1})
        action = dict(action="A22_CONTINUITY_0_TO_2", result="READY", after=dict(latestFeedSelection=trace))
        result = score(dict(actions=[action, action]))
        self.assertEqual(result["preparedMedia"]["measured"], 1)
        self.assertEqual(result["nextUiFrame"]["missing"], 1)
        self.assertIn("MISSING_OR_STALE_SELECTION_TRACE", result["issues"][1]["reasons"])

    def test_cpu_cost_requires_matched_arms_and_denominator(self):
        comparison = dict(pair="HUD", status="MATCHED_SCREENING_ONLY")
        report = dict(networkRouteStable=True, artifactIdentityVerified=True, cells=[
            dict(pair="HUD", candidate=i == 1, cpuMs=cpu, cpuObservationMs=12000,
                 systemSamples=[{"pssKiB": memory}]) for i,(cpu,memory) in enumerate([(12000,100),(9000,109)])])
        result = pair_result(report, comparison)
        self.assertEqual(result["cpuRelativePercent"], -25)
        self.assertFalse(result["cpuAndMemoryTargetsMet"])
        comparison["status"] = "MATCHED_TRANSITION_SCREEN_ONLY"
        self.assertNotIn("cpuRelativePercent", pair_result(report, comparison))
        report["cells"].append(report["cells"][0])
        self.assertEqual(pair_result(report, comparison)["result"], "MISSING_OR_DUPLICATE_ARM")
